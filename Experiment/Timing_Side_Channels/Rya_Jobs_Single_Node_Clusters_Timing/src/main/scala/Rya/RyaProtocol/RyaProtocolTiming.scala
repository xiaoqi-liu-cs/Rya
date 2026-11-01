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
      // FixedLengthText bytes are constructed before this protocol starts.  The
      // weaver protocol only reads the key and moves the payload by reference.
      recordsRDD: RDD[(Int, Array[Byte])],
      config: RyaConfig,
      numFields: Int,
      numUniqueKeys: Int,
      metrics: RyaMetrics,
      nGlobalTotal: Int,
      recordBytes: Int   // PUBLIC wire size of every weaver -> reducer pair (FixedLengthText)
  )(implicit sc: SparkContext): (RDD[(Int, Array[Byte])], Array[Int], Array[Int],
                                 org.apache.spark.util.CollectionAccumulator[(Int, Array[Int])]) = {

    // ===============================================================================================
    // Step 1: Random Shuffle (Mapper -> Weavers)
    // ===============================================================================================
    // Distributed Equal-Length Uniform Shuffle
    println(s"\n[RYA 1] Executing Distributed Equal-Length Uniform Shuffle across Mappers...")

    // Random distribution (paper Sec. 5, Phase 1): every pair goes to the weaver an independent w-sided die picks, so n_w is
    // Binomial(n, 1/w). One SecureRandom seed per run, drawn on the driver; mapper m rolls OALLOC.dice(seed, m).
    val diceSeed = OALLOC.newDiceSeed()

    // Highly OPTIMIZED low memory overhead for SGX
    var recordsRDD_Shuffled = recordsRDD.zipWithIndex().mapPartitionsWithIndex { (mIdx, iter) =>
      val chunkSize = 100000 // Process 100k records at a time to prevent JVM OOM
      val buffer = new Array[(Int, (Int, Array[Byte]))](chunkSize)
      val rand = new scala.util.Random(42 ^ mIdx)
      // This mapper's die
      val dice = OALLOC.dice(diceSeed, mIdx)
      // We return a CUSTOM Iterator. Spark will only pull data
      // from this iterator when the final Action (like .count) is called.
      new Iterator[(Int, (Int, Array[Byte]))] {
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

            // [RANDOM ROUTING] (paper Sec. 5, Phase 1) The die picks the weaver, independently of the pair.
            // zipWithIndex is kept so that Step 1 runs the same Spark jobs as Weave's Step 1; only the target
            // weaver differs from the round-robin globalIdx % w.
            val targetWeaver = dice.nextInt(config.numWeavers)

            // Payloads are already fixed-length bytes.  OHIST consumes the key
            // and OALLOC later sorts/moves the same byte-array references.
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
        override def next(): (Int, (Int, Array[Byte])) = {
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
    // RDD becomes strictly RDD[(Int, Array[Byte])] (Key, fixed-length record).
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
      val runtimeOHIST = WorkerRuntimeTiming.snapshot()

      // Streaming read ONLY keys to avoid .toArray GC Spiral of massive Record Strings
      val wKeysBuilder = scala.collection.mutable.ArrayBuilder.make[Int]()
      // Timing boundary: TimedIO.pull charges the pull only; the loop below counts as phase CPU.
      val iterTimed = TimedIO.pull(iter, metrics.ohistInAcc, null, metrics.ohistInPw, null,
                                   metrics.ohistRuntime.inputThreadCpuPw)
      while (iterTimed.hasNext) {
         wKeysBuilder += (iterTimed.next()._1)
      }

      // Extract purely the records for this weaver
      val wKeys = wKeysBuilder.result()
      wKeysBuilder.clear()

      // Execute Rya Doubly-Oblivious histogram creation.
      // HistogramMethod picks OHIST or Sort+Align from OHIST_METHOD.
      val localHist = HistogramMethod.run(wKeys, config.batchSize, numUniqueKeys)

      // End Record time for the current Weaver's OHIST (CPU + I/O)
      metrics.addOhistTotal(System.nanoTime() - startOHIST)
      metrics.ohistRuntime.recordTotal(runtimeOHIST)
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

    // real_counts(j): how many REAL pairs the balanced allocation below gives reducer j, in total. It is the array
    // the Global Median job needs to locate the midpoint. Every weaver's OALLOC returns its own RealCnt with its
    // partitions (Alg. 5); the master sums them (OALLOC.realCountsFromOALLOC, Step 3.5) when Global Median needs them
    // before its reducers start, otherwise after the timed run for the per-worker report (OALLOC.sumRealCounts).
    val realCounts = new Array[Int](config.numReducers)

    // The input byte cache was created before RyaProtocol so that the String cache
    // can be released.  OHIST has now materialised recordsRDD_Shuffled; retain that
    // cache for OALLOC and release the earlier one before the heavy allocation step.
    recordsRDD.unpersist(blocking = false)


    // ===============================================================================================
    // Step 3: RYA OALLOC (Balanced Allocation -> Reducers)
    // ===============================================================================================
    println(s"\n[RYA 3] Executing OALLOC distributed across ${config.numWeavers} Weavers...")

    // Every weaver returns its RealCnt with its partitions (Alg. 5); keyed by weaver, so a recomputed task cannot
    // count twice.
    val realCountsAcc = sc.collectionAccumulator[(Int, Array[Int])]("Rya_OALLOC_RealCounts")

    // Stream `recordsRDD_Shuffled` directly into OALLOC by zipping with tiny `localHistRDD`
    var oallocResultRDD = localHistRDD.zipPartitions(recordsRDD_Shuffled, preservesPartitioning = true) { (histIter, recordsIter) =>
      if (histIter.hasNext) {
        val (wIdx, wLocalHist) = histIter.next()

        // ========================================
        // Record CPU +I/O time for OALLOC of local Weaver
        val startOALLOC = System.nanoTime()
        val runtimeOALLOC = WorkerRuntimeTiming.snapshot()

        // Pass the Iterator directly to OALLOC instead of massive memory Arrays!
        val (partitions, wRealCounts) = OALLOC.runOALLOC(
          recordsIter,
          wLocalHist,
          globalHistogramBroadcast.value,
          config.numReducers,
          config.numWeavers,
          config.alpha,
          numFields,
          recordBytes,
          nGlobalTotal,
          wIdx,  // Current Weaver ID
          metrics.oallocInAcc,
          metrics.oallocInPw,
          metrics.oallocRuntime.inputThreadCpuPw,
          metrics.oallocBuildNonPullPw,
          metrics.oallocSortPw,
          metrics.oallocSplitPw
        )
        realCountsAcc.add((wIdx, wRealCounts))

        // End Record time for the current Weaver's OALLOC (CPU + I/O)
        metrics.addOallocTotal(System.nanoTime() - startOALLOC)
        metrics.oallocRuntime.recordTotal(runtimeOALLOC)
        // ========================================

        // Flatten the SoA partitions back to Tuples for Spark
        // (ReducerID, (Key, Array[String]) encoded as recordBytes bytes)
        val TIMED_CHUNK = 65536
        partitions.indices.iterator.flatMap { rIdx =>
          val (pKeys, pRecords) = partitions(rIdx)
          // Free Memory
          partitions(rIdx) = null

          val size = pKeys.length
          (0 until size by TIMED_CHUNK).iterator.flatMap { off =>
            val tOut = System.nanoTime()
            val runtimeOut = WorkerRuntimeTiming.snapshot()
            val len = math.min(TIMED_CHUNK, size - off)
            val buf = new Array[(Int, (Int, Array[Byte]))](len)
            var i = 0
            // The records are already FixedLengthText bytes (Step 1), reals and the shared dummy alike:
            // every slot costs the same reference copy.
            while (i < len) { buf(i) = (rIdx, (pKeys(off + i), pRecords(off + i))); i += 1 }
            val dOut = System.nanoTime() - tOut
            metrics.addOallocTotal(dOut)   // part of the phase total
            metrics.addOallocOut(dOut)    // and separately attributed to output build
            metrics.oallocRuntime.recordSeparateOutput(runtimeOut)
            buf.iterator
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
    //    dummy records padding, every Weaver sends EXACTLY C(lambda) records to every Reducer (Alg. 5;
    //    pairQuota(w, j) with OALLOC_SECURITY=off), and every record is a byte array of the same length (FixedLengthText).
    //    When partitionBy executes, Spark's network layer (Netty) will transfer completely uniform
    //    byte blocks across the cluster. An adversary observing the network switch will see a uniform
    //    traffic matrix, fully hiding the actual skewed data distribution.
    //    Therefore, we MUST use partitionBy to invoke the physical network Stage boundary, while
    //    Rya provides the logical security layer on top.
    // Inside the reducer every pair stays the fixed-length byte array it arrived as, keyed by the key
    // read from its fixed offset. It is decoded only where a job needs a field or a result has to be
    // shown, so a reducer never holds 2N/r records as Array[String] (~1 KB each for NY Taxi).
    // Global Median: run OALLOC's map stage first (RyaMapStage; the reducer job reuses its shuffle output, OALLOC runs
    // once) so that the master holds the weavers' real_counts before the reducers start; every other job stays one
    // lazy job.
    val toReducers = oallocResultRDD.partitionBy(new HashPartitioner(config.numReducers))
    if (OALLOC.needsRealCountsEarly(config.jobType)) {
      val total = OALLOC.realCountsFromOALLOC(sc, toReducers, realCountsAcc, config.numWeavers, config.numReducers)
      System.arraycopy(total, 0, realCounts, 0, config.numReducers)
    }
    val finalReducerRDD = toReducers
      .mapPartitions(_.map(_._2), preservesPartitioning = true)

    // Free Memory
    recordsRDD_Shuffled = null
    localHistRDD = null
    oallocResultRDD = null

    // Return final distributed RDD, globalHistogram and real_counts back to RyaJobs for
    // Reducer-Side computation. real_counts is what Global Median turns into (r_target, i_target).
    // realCountsAcc: the weavers' RealCnt, for the per-worker report after the timed run.
    (finalReducerRDD, globalHistogram, realCounts, realCountsAcc)
  }
}
