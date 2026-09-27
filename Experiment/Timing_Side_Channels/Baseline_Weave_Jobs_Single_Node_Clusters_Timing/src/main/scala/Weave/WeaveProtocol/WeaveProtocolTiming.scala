package Weave

// Spark dependencies
import org.apache.spark.{SparkConf, SparkContext, HashPartitioner}
import org.apache.spark.rdd.RDD
// StorageLevel for memory optimization if memory is not enough
import org.apache.spark.storage.StorageLevel

object WeaveProtocol {

  // ===============================================================================================
  // Start Weave Protocol
  // ===============================================================================================
  def runWeave(
      // FixedLengthText bytes are built before WeaveProtocol starts, so the
      // random shuffle, histogram, and allocator never retain Array[String] rows.
      recordsRDD: RDD[(Int, Array[Byte])],
      config: WeaveConfig,
      numFields: Int,
      nGlobalTotal: Int,
      metrics: WeaveMetrics,
      recordBytes: Int   // PUBLIC wire size of every weaver -> reducer pair (FixedLengthText)
  )(implicit sc: SparkContext): (RDD[(Int, Array[Byte])], scala.collection.Map[Int, Int]) = {

    // ===============================================================================================
    // Step 1: Random Shuffle (Mapper -> Weavers)
    // ===============================================================================================
    // Distributed Equal-Length Uniform Shuffle
    println(s"\n      [WEAVE 1] Executing Distributed Equal-Length Uniform Shuffle across Mappers...")
    
    val startTime = System.nanoTime()
    
    // Highly OPTIMIZED low memory overhead for SGX
    var recordsRDD_Shuffled = recordsRDD.zipWithIndex().mapPartitionsWithIndex { (mIdx, iter) =>
      val chunkSize = 100000 // Process 100k records at a time to prevent JVM OOM
      val buffer = new Array[(Int, (Int, Array[Byte]))](chunkSize)
      val rand = new scala.util.Random(42 ^ mIdx)
      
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
    // MUST keep this persist because `recordsRDD_Shuffled` is consumed TWICE (by HIST and ALLOC).
    .persist(StorageLevel.MEMORY_AND_DISK_SER)


    // ===============================================================================================
    // Step 2: WEAVE HISTOGRAM (Weaver Local Histograms) & Step 2.5: Broadcast and Aggregate Global Histogram
    // ===============================================================================================
    println(s"\n      [WEAVE 2] Executing Weave Local Histogram distributed across ${config.numWeavers} Weavers & Broadcast result...")
    
    // [Spark: MapPartitions to execute OHIST locally on each Weaver and collect results]
    // We compute local histograms by streaming directly over the persisted recordsRDD_Shuffled.
    var localHistRDD = recordsRDD_Shuffled.mapPartitionsWithIndex { (wIdx, iter) =>

      // ========================================
      // Record time for HIST of local Weaver
      val startHIST = System.nanoTime()
      val runtimeHIST = WorkerRuntimeTiming.snapshot()
      
      // Weave Non-Oblivious Local Histogram with Beta Sampling
      val localHist = scala.collection.mutable.HashMap[Int, Int]()
      val rand = new scala.util.Random(config.globalSeed ^ wIdx)
      
      // Beta Sampling: Stream directly via iterator, NO ArrayBuilder needed!
      //
      // NOTE ON THE TIMING BREAKDOWN: Weave counts into the histogram INSIDE the read loop, so
      // its HIST work cannot be separated from the deserialisation and the whole phase is
      // charged to "consume shuffle input"; HIST CPU therefore reads 0.0000 s. This is not a
      // missing measurement, it is what fusing the two costs looks like. Rya's OHIST must
      // materialise the key array first and then run the oblivious bin-and-sum over it, so its
      // two costs are separable and both appear.
      // Timing boundary: TimedIO.pull charges the pull only; the loop below counts as phase CPU.
      val iterTimed = TimedIO.pull(iter, metrics.histInAcc, null, metrics.histInPw, null,
                                   metrics.histRuntime.inputThreadCpuPw)
      while (iterTimed.hasNext) {
         val tuple = iterTimed.next()
         val k = tuple._1
         if (rand.nextDouble() < config.beta) {
           // Use serialization-safe getOrElse
           localHist.update(k, localHist.getOrElse(k, 0) + 1)
         }
      }
      
      // End Record time for the current Weaver's Hist (CPU + I/O)
      metrics.addHistTotal(System.nanoTime() - startHIST)
      metrics.histRuntime.recordTotal(runtimeHIST)
      // ========================================
      
      // Yield the localHist along with its partition index so it can be zipped later
      Iterator((wIdx, localHist))
    }.persist(StorageLevel.MEMORY_AND_DISK_SER)
    
    // [Spark: treeAggregate combines localHistograms scalably across the cluster to obtain globalHistogram]
    val rawGlobalHistogram = localHistRDD.treeAggregate(scala.collection.mutable.HashMap[Int, Int]())(
      seqOp = (acc, histTuple) => { 
          val hist = histTuple._2
          for ((k, v) <- hist) acc.update(k, acc.getOrElse(k, 0) + v)
          acc 
      },
      combOp = (acc1, acc2) => { 
          for ((k, v) <- acc2) acc1.update(k, acc1.getOrElse(k, 0) + v)
          acc1 
      }
    )
    
    // Scale back using 1 / Beta
    val scaledGlobalHistogram = rawGlobalHistogram.map { case (k, v) => k -> (v / config.beta).toInt }.toMap
    // [Spark: Broadcast the global histograms for ALLOC]
    val globalHistogramBroadcast = sc.broadcast(scaledGlobalHistogram)

    // HIST has materialised recordsRDD_Shuffled.  The caller created the input
    // cache before this protocol specifically to release the parsed String cache;
    // release that earlier byte cache before the allocator builds its large SoA.
    recordsRDD.unpersist(blocking = false)
    

    // ===============================================================================================
    // Step 3: WEAVE ALLOC (Balanced Allocation -> Reducers)
    // ===============================================================================================
    println(s"\n[WEAVE 3] Executing Weave Balanced Allocation distributed across ${config.numWeavers} Weavers...")
    
    // Calculates Best-Fit on the scaled HashMap. Introduces Delta noise 
    // to compensate for sampling variance. Injects Fake records using Alpha load threshold.
    var allocResultRDD = localHistRDD.zipPartitions(recordsRDD_Shuffled, preservesPartitioning = true) { (histIter, recordsIter) =>
      if (histIter.hasNext) {
        val (wIdx, wLocalHist) = histIter.next()
      
        // ========================================
        // Record time for Alloc of local Weaver
        val startALLOC = System.nanoTime()
        val runtimeALLOC = WorkerRuntimeTiming.snapshot()
        
        // 1. Compute Next-Fit
        // Target Quota with Delta Padding, Target Quota = Ceil[ (1 + Delta) * Alpha * N / R ]
        val nr_global_target = math.ceil((1.0 + config.delta) * config.alpha * nGlobalTotal / config.numReducers).toInt
        val (nr_global_final, assignmentMap, cGlobalLoads) = computeWeaveNextFitStrategy(
          globalHistogramBroadcast.value, config.numReducers, nr_global_target
        )
        
        // Direct allocation using Scala ArrayBuilder
        var reducerRecords = Array.fill(config.numReducers)(scala.collection.mutable.ArrayBuilder.make[Array[Byte]]())
        var reducerKeys = Array.fill(config.numReducers)(scala.collection.mutable.ArrayBuilder.make[Int]())
        
        // 2. Populate real items
        // Process records directly from the iterator.
        // Timing boundary: TimedIO.pull charges the pull only; the loop below counts as phase CPU.
        val recordsIterTimed = TimedIO.pull(recordsIter, metrics.allocInAcc, null, metrics.allocInPw, null,
                                             metrics.allocRuntime.inputThreadCpuPw)
        while (recordsIterTimed.hasNext) {
          val tuple = recordsIterTimed.next()
          val key = tuple._1
          val record = tuple._2
          // If key was completely missed by 1% sampling, fallback to hash-based routing safely
          val targetReducer = assignmentMap.getOrElse(key, math.abs(key.hashCode) % config.numReducers)
          reducerRecords(targetReducer) += record
          reducerKeys(targetReducer) += key
        }
        
        // 3. Populate Dummy items using a shared reference
        // The dummy is already in the same fixed-length byte representation as
        // a real input record, matching Rya's OALLOC representation.
        val w_prob = 1.0 / config.numWeavers
        // Seeded random for deterministic coin flips if necessary, or just standard random
        val rand = new scala.util.Random(config.globalSeed ^ wIdx)
        for (r <- 0 until config.numReducers) {
          // Use the auto-adjusted nr_global_final
          val d_val = math.max(0, nr_global_final - cGlobalLoads(r)) // Remaining capacity
          for (_ <- 0 until d_val) {
            if (rand.nextDouble() < w_prob) {
              reducerRecords(r) += FixedLengthText.filler(numFields, recordBytes) // Inject Dummy Element for balanced network traffic
              reducerKeys(r) += Int.MaxValue         // the dummy tag the reducer jobs already filter on
            }
          }
        }
        
        // End Record time for the current Weaver's Alloc (CPU + I/O)
        metrics.addAllocTotal(System.nanoTime() - startALLOC)
        metrics.allocRuntime.recordTotal(runtimeALLOC)
        // ========================================
      
        // Flatten the SoA partitions back to Tuples for Spark
        // [TIMING FIX] Materialising the output tuples that the shuffle writer will consume is
        // part of this phase's cost, and Opaque's COLUMNSORT already charges the identical work to
        // its shuffle accumulator (inside permute's flatMap), five times over. Leaving it uncounted
        // here made the protocol-phase numbers of the two arms measure different things. It is timed
        // in fixed 64K chunks so the memory footprint stays bounded (the previous lazy iterator
        // never held more than one tuple) and so System.nanoTime is amortised over 65536 elements
        // instead of being called per element, where it would dominate the work it measures.
        val TIMED_CHUNK = 65536
        reducerRecords.indices.iterator.flatMap { rIdx =>
          val recordsArr = reducerRecords(rIdx).result()
          val size = recordsArr.length
          val keysArr = reducerKeys(rIdx).result()
          reducerKeys(rIdx).clear()
          reducerKeys(rIdx) = null

          // Free Memory
          reducerRecords(rIdx).clear()
          reducerRecords(rIdx) = null

          // (ReducerID, (key, FixedLengthText bytes)); no String -> bytes conversion
          // remains inside the allocator.
          (0 until size by TIMED_CHUNK).iterator.flatMap { off =>
            val tOut = System.nanoTime()
            val runtimeOut = WorkerRuntimeTiming.snapshot()
            val len = math.min(TIMED_CHUNK, size - off)
            val buf = new Array[(Int, (Int, Array[Byte]))](len)
            var i = 0
            while (i < len) { buf(i) = (rIdx, (keysArr(off + i), recordsArr(off + i))); i += 1 }
            val dOut = System.nanoTime() - tOut
            metrics.addAllocTotal(dOut)   // part of the phase total
            metrics.addAllocOut(dOut)    // and separately attributed to output build
            metrics.allocRuntime.recordSeparateOutput(runtimeOut)
            buf.iterator
          }
        }
      } else Iterator.empty
    }
    
    
    // ===============================================================================================
    // Step 3.5: Final Distribution via Spark (Merge Reducer Inputs)
    // ===============================================================================================
    println("\n      [WEAVE 3.5] Distributing Records to Final Reducers via Spark...")
    // This is the end of the Protocol. We return the final distributed RDD directly.
    
    // Q: partitionBy triggers Spark's native, insecure ShuffleManager. Does this leak access patterns?
    // A: NO. Spark's ShuffleManager is a physical transport mechanism. It leaks data ONLY if the 
    //    network volume varies depending on the underlying data distribution. 
    //    However, in Step 3 (Weave ALLOC), we meticulously shaped the traffic matrix. Because of the
    //    dummy records padding, every Weaver sends the same number of records to every Reducer in
    //    expectation (the 1/w coin above), and every record is a byte array of the same length
    //    (FixedLengthText), so a dummy costs exactly as many bytes on the wire as a real record.
    //    When partitionBy executes, Spark's network layer (Netty) will transfer completely uniform
    //    byte blocks across the cluster. An adversary observing the network switch will see a uniform 
    //    traffic matrix, fully hiding the actual skewed data distribution. 
    //    Therefore, we MUST use partitionBy to invoke the physical network Stage boundary, while 
    //    Weave provides the logical security layer on top.
    // Inside the reducer every pair stays the fixed-length byte array it arrived as, keyed by the key
    // read from its fixed offset (the same as Rya): decoded only where a job reads a field or a result
    // is shown, so a reducer never holds all its records as Array[String] (~1 KB each for NY Taxi).
    val finalReducerRDD = allocResultRDD.partitionBy(new HashPartitioner(config.numReducers))
      .mapPartitions(_.map(_._2), preservesPartitioning = true)

    // Free Memory
    recordsRDD_Shuffled = null
    localHistRDD = null
    allocResultRDD = null
    
    // Back to WeaveJobs for Reducer-Side computation.
    (finalReducerRDD, scaledGlobalHistogram)
  }
  
  
  // ===============================================================================================
  // NextFit: Calculates the routing plan based on the scaled-up sampled histogram.
  // We dynamically adjust Alpha if it's too small.
  // We MUST sort the keys first before Best-Fit to ensure all Weavers compute the EXACT same routing table because of HashMap.
  // ===============================================================================================
  def computeWeaveNextFitStrategy(
      globalHistogram: scala.collection.Map[Int, Int],
      numReducers: Int,
      nr_global: Int
  ): (Int, scala.collection.Map[Int, Int], Array[Int]) = {
    
    // We strictly use an array of sorted key-value pairs to prevent out-of-order execution trace leakage.
    val sortedPairs = globalHistogram.toSeq.sortBy(_._1).toArray
    val k_len = sortedPairs.length
    
    // Check whether the current alpha works, and adjust if needed (OALLOC logic)
    var adjustedNrGlobal = nr_global
    val maxFreq = if (k_len > 0) sortedPairs.map(_._2).max else 0
    if (adjustedNrGlobal < maxFreq) {
        adjustedNrGlobal = maxFreq
    }

    // Local look-ahead simulation function
    def checkFit(capacity: Int): Boolean = {
        var binsUsed = 0
        var currentBinLoad = 0
        // Weave Paper Sec 3.4: Must iterate in deterministic order (e.g., sorted keys) 
        // to match routing tables across all independent Weavers.
        // Reuse the globally sorted array instead of re-sorting inside the while loop!
        for (i <- 0 until k_len) {
            val freq = sortedPairs(i)._2
            if (freq > 0) {
                if (currentBinLoad + freq > capacity) {
                    binsUsed += 1
                    currentBinLoad = freq
                } else {
                    currentBinLoad += freq
                }
            }
        }
        binsUsed < numReducers
    }

    var fits = checkFit(adjustedNrGlobal)
    while (!fits) {
        adjustedNrGlobal += 1
        fits = checkFit(adjustedNrGlobal)
    }

    // If alpha was too conservative, log warning with newly recalibrated factors
    if (adjustedNrGlobal > nr_global) {
        val n_global = globalHistogram.values.sum
        val adjustedAlpha = (adjustedNrGlobal.toDouble * numReducers) / n_global
        println(Console.RED + f"      [WARNING] Alpha is too small! nr_global auto-adjusted from $nr_global to $adjustedNrGlobal. Adjusted Alpha = $adjustedAlpha%.2f" + Console.RESET)
    }

    // ===============================================================================================
    // Start Next-Fit Mapping
    val C_global = Array.fill(numReducers)(0)
    val assignmentMap = scala.collection.mutable.HashMap[Int, Int]()

    var currentReducer = 0
    var currentLoad = 0

    // Forward Linear Scan modeled precisely after OALLOC.scala to compute global estimates
    for (i <- 0 until k_len) {
        val key = sortedPairs(i)._1
        val freq_global = sortedPairs(i)._2
        
        // Weave Algorithm 1 condition: check if adding current load overflows adjusted capacity
        val spaceDiff = adjustedNrGlobal - (currentLoad + freq_global)
        val freqIsPositive = if (freq_global > 0) 1 else 0
        
        // If spaceDiff < 0, the sign bit will be 1 when shifted right by 31
        val exceeds = ((spaceDiff >>> 31) & 1) & freqIsPositive
        
        // Obliviously transition to the next reducer partition via conditional arithmetic assignments
        currentReducer = currentReducer + exceeds
        currentLoad = if (exceeds == 1) 0 else currentLoad
        
        // Boundary defense: wrap remaining excessive items safely to prevent IndexOutOfBoundsException
        val cappedReducer = if (currentReducer >= numReducers) numReducers - 1 else currentReducer

        assignmentMap(key) = cappedReducer
        currentLoad += freq_global
        
        // Maintain global allocation counts for downstream random dummy quotas calculation
        C_global(cappedReducer) += freq_global
    }

    (adjustedNrGlobal, assignmentMap, C_global)
  }
  // ===============================================================================================
}
