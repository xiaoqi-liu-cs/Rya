package Rya

import scala.io.Source
import java.time.format.DateTimeFormatter

// Spark dependencies
import org.apache.spark.{SparkConf, SparkContext, HashPartitioner}
import org.apache.spark.rdd.RDD
// StorageLevel for memory optimization if memory is not enough
import org.apache.spark.storage.StorageLevel

object RyaProtocol {
  
  // ===============================================================================================
  def runRya(
      recordsRDD: RDD[(Int, Array[String])],
      config: RyaConfig,
      numFields: Int,
      numUniqueKeys: Int,
      metrics: RyaMetrics,
      nGlobalTotal: Int
  )(implicit sc: SparkContext): (RDD[(Int, (Int, Array[String]))], Array[Int]) = {

    // ===============================================================================================
    // Step 1: Random Shuffle (Mapper -> Weavers)
    // ===============================================================================================
    // Distributed Equal-Length Uniform Shuffle
    println(s"\n[RYA 1] Executing Distributed Equal-Length Uniform Shuffle across Mappers...")
    
    // Highly OPTIMIZED low memory overhead for SGX
    var recordsRDD_Shuffled = recordsRDD.zipWithIndex().mapPartitionsWithIndex { (mIdx, iter) =>
      val chunkSize = 100000 // Process 100k records at a time to prevent JVM OOM
      val buffer = new Array[(Int, (Int, Array[String]))](chunkSize)
      val rand = new scala.util.Random(42 ^ mIdx)
      // localIdx keeps track of how many items we have emitted 
      // globally across all chunks in this partition. Used for Round-Robin
      var localIdx = 0
      
      // We return a CUSTOM Iterator. Spark will only pull data 
      // from this iterator when the final Action (like .count) is called.
      new Iterator[(Int, (Int, Array[String]))] {
        var bufferSize = 0 // How many valid items are currently in the buffer
        var bufferPtr = 0  // The pointer to the next item we should emit
        
        // refill the buffer when it runs empty
        private def loadNextChunk(): Unit = {
          bufferSize = 0
          bufferPtr = 0
          // Pull up to `chunkSize` items from the upstream RDD
          while (iter.hasNext && bufferSize < chunkSize) {
            val tupleWithGlobalIdx = iter.next()
            val tuple = tupleWithGlobalIdx._1 // (Key, Record)
            val globalIdx = tupleWithGlobalIdx._2
            
            // [ROUND-ROBIN ROUTING]
            // 0 goes to Weaver0, 1 to Weaver1, 2 to Weaver0...
            // We use the strictly global index to guarantee the network traffic matrix 
            // is EXACTLY equal in size globally.
            val targetWeaver = (globalIdx % config.numWeavers).toInt
            
            buffer(bufferSize) = (targetWeaver, tuple)
            bufferSize += 1
          }
          
          // Local Fisher-Yates shuffle. O(N) complexity
          // Now we have a chunk of data in memory, we randomly swap elements.
          for (i <- bufferSize - 1 to 1 by -1) {
            val j = rand.nextInt(i + 1)
            val temp = buffer(i)
            buffer(i) = buffer(j)
            buffer(j) = temp
          }
        }

        override def hasNext: Boolean = {
          // If we reached the end of our current chunk, try to load the next chunk.
          if (bufferPtr >= bufferSize) loadNextChunk()
          // If after trying to load, we still have items, return true.
          bufferPtr < bufferSize
        }

        // Spark calls next() to actually grab the data tuple.
        override def next(): (Int, (Int, Array[String])) = {
          if (!hasNext) throw new NoSuchElementException("End of Iterator")
          
          // Grab the next shuffled item from our buffer
          val result = buffer(bufferPtr)
          buffer(bufferPtr) = null // Explicitly free reference for GC!
          bufferPtr += 1
          
          // Return (targetWeaver, (Key, Record))
          result
        }
      }
    }.partitionBy(new org.apache.spark.HashPartitioner(config.numWeavers))
    // partitionBy retains the targetWeaver ID in the tuple. We MUST drop it here so downstream
    // RDD becomes strictly RDD[(Int, Array[String])] (Key, Record). 
    // preservesPartitioning=true ensures Spark doesn't accidentally trigger another shuffle.
    .mapPartitions(_.map(_._2), preservesPartitioning = true)
    // Stream it in memory.
    .persist(StorageLevel.MEMORY_AND_DISK_SER)
    
    
    // ===============================================================================================
    // Step 2: RYA OHIST (Weaver Local Histograms) & Step 2.5: Broadcast and Aggregate Global Histogram
    // ===============================================================================================
    println(s"\n[RYA 2] Executing RYA OHIST distributed across ${config.numWeavers} Weavers & Broadcast result...")
        
    // [Spark: MapPartitions to execute OHIST locally on each Weaver and collect results]
    // We compute local histograms by streaming directly over the persisted recordsRDD_Shuffled.
    // This avoids creating massive "wKeys" and "wRecords" Array byproduct bottlenecks!
    var localHistRDD = recordsRDD_Shuffled.mapPartitionsWithIndex { (wIdx, iter) =>
      
      // ========================================
      // Record CPU +I/O time for OHIST of local Weaver
      val startOHIST = System.nanoTime()
      
      // Streaming read ONLY keys to avoid .toArray GC Spiral of massive Record Strings
      val wKeysBuilder = scala.collection.mutable.ArrayBuilder.make[Int]()
      while (iter.hasNext) {
         wKeysBuilder += (iter.next()._1)
      }
    
      // Extract purely the records for this weaver
      val wKeys = wKeysBuilder.result()
      wKeysBuilder.clear()

      // Execute Rya Doubly-Oblivious histogram creation.
      // HistogramMethod picks OHIST or Sort+Align from OHIST_METHOD.
      val localHist = HistogramMethod.run(wKeys, config.batchSize, numUniqueKeys)
      
      // End Record time for the current Weaver's OHIST (CPU + I/O)
      metrics.ohistTimeAcc.add(System.nanoTime() - startOHIST)
      // ========================================
      
      // Yield the localHist along with its partition index so it can be zipped later
      Iterator((wIdx, localHist))
    }.persist(StorageLevel.MEMORY_AND_DISK_SER)

    // [Spark: treeAggregate combines localHistograms scalably across the cluster to obtain globalHistogram]
    val globalHistogram = localHistRDD.map(_._2).treeAggregate(new Array[Int](numUniqueKeys))(
      seqOp = (acc, hist) => {
          for (i <- acc.indices) acc(i) += hist(i)
          acc
      },
      combOp = (acc1, acc2) => {
          for (i <- acc1.indices) acc1(i) += acc2(i)
          acc1
      }
    )
        
    // [Spark: Broadcast the global histograms for OALLOC]
    val globalHistogramBroadcast = sc.broadcast(globalHistogram)

    
    // ===============================================================================================
    // Step 3: RYA OALLOC (Balanced Allocation -> Reducers)
    // ===============================================================================================
    println(s"\n[RYA 3] Executing OALLOC distributed across ${config.numWeavers} Weavers...")

    // Stream `recordsRDD_Shuffled` directly into OALLOC by zipping with tiny `localHistRDD`
    var oallocResultRDD = localHistRDD.zipPartitions(recordsRDD_Shuffled, preservesPartitioning = true) { (histIter, recordsIter) =>
      if (histIter.hasNext) {
        val (wIdx, wLocalHist) = histIter.next()
        
        // ========================================
        // Record CPU +I/O time for OALLOC of local Weaver
        val startOALLOC = System.nanoTime()
        
        // Pass the Iterator directly to OALLOC instead of massive memory Arrays!
        val partitions = OALLOC.runOALLOC(
          recordsIter,
          wLocalHist, 
          globalHistogramBroadcast.value, 
          config.numReducers, 
          config.numWeavers, 
          config.alpha, 
          numFields,
          nGlobalTotal,
          wIdx  // Current Weaver ID
        )
        
        // End Record time for the current Weaver's OALLOC (CPU + I/O)
        metrics.oallocTimeAcc.add(System.nanoTime() - startOALLOC)
        // ========================================
        
        // Flatten the SoA partitions back to Tuples for Spark
        // (ReducerID, (Key, Array[String]))
        partitions.indices.iterator.flatMap { rIdx =>
          val (pKeys, pRecords) = partitions(rIdx)
          // Free Memory
          partitions(rIdx) = null
          
          val size = pKeys.length
          (0 until size).iterator.map { i =>
             (rIdx, (pKeys(i), pRecords(i)))
          }
        }
      } else Iterator.empty
    }
    

    // ===============================================================================================
    // Step 3.5: Final Distribution via Spark (Merge Reducer Inputs)
    // ===============================================================================================
    println("\n[RYA 3.5] Distributing Records to Final Reducers via Spark...")
    
    // Q: partitionBy triggers Spark's native, insecure ShuffleManager. Does this leak access patterns?
    // A: NO. Spark's ShuffleManager is a physical transport mechanism. It leaks data ONLY if the 
    //    network volume varies depending on the underlying data distribution. 
    //    However, in Rya OALLOC, we meticulously shaped the traffic matrix. Because of the
    //    dummy records padding, every Weaver now holds EXACTLY the same number of records destined 
    //    for every Reducer. 
    //    When partitionBy executes, Spark's network layer (Netty) will transfer completely uniform
    //    byte blocks across the cluster. An adversary observing the network switch will see a uniform 
    //    traffic matrix, fully hiding the actual skewed data distribution. 
    //    Therefore, we MUST use partitionBy to invoke the physical network Stage boundary, while 
    //    Rya provides the logical security layer on top.
    val finalReducerRDD = oallocResultRDD.partitionBy(new HashPartitioner(config.numReducers))

    // Free Memory
    recordsRDD_Shuffled = null
    localHistRDD = null
    oallocResultRDD = null

    // Return final distributed RDD, globalHistogram back to RyaJobs for Reducer-Side computation.
    (finalReducerRDD, globalHistogram)
  }
}
