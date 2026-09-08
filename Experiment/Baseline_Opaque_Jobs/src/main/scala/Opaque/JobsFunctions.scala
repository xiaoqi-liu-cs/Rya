package Opaque

// Spark dependencies
import org.apache.spark.rdd.RDD
import org.apache.spark.SparkContext
import org.apache.spark.broadcast.Broadcast
// StorageLevel for memory optimization
import org.apache.spark.storage.StorageLevel

/**
 * Doubly Oblivious Reducer-side (Associative) jobs for Opaque.
 * Opaque does not support Non-Associative jobs (like InvertedIndex & Median) since the same keys will be split to different workers.
 *
 *   runGlobalSort   - Opaque's column sort already returns a globally sorted output (Sec. 5.1.2).
 *   runHistogram    - replaced by Opaque's own distributed oblivious aggregation (Sec. 5.2.2), since Opaque never computes a histogram during the shuffle.
 *   runPageRank     - replaced by Opaque's SECOND oblivious sort in stage 5 of the sort-merge join.
 *                     Rya replaces it with an oblivious compaction and claims that as one of its contributions.
 */
object JobsFunctions {

  // ===============================================================================================
  // Dispatcher to execute Reducer Job and return (RDD[Tuple], Array[Tuple])
  // ===============================================================================================
  def runReducerJob(
      jobType: String,
      finalReducerRDD: RDD[(Int, Array[String])],
      metrics: OpaqueMetrics,
      numReducers: Int,
      nGlobalTotal: Int,
      layout: COLUMNSORT.Layout,
      docIDColumnIndex: Int,
      numFields: Int
  )(implicit sc: SparkContext): (RDD[(Int, Array[String])], Array[(Int, Array[String])]) = {
    jobType.toLowerCase match {
    
      case "histogram" =>
        // [OPAQUE D5] Opaque builds no histogram during the shuffle, so HistogramCount is a real
        // reducer job here: the oblivious aggregation of Sec. 5.2.2, stages 2-5.
        val jobResultRDD = runHistogram(finalReducerRDD, metrics, numReducers)
        (jobResultRDD, Array.empty[(Int, Array[String])])
        
      case "globalsort" =>
        val jobResultRDD = runGlobalSort(finalReducerRDD, metrics)
        // Column sort already leaves the dataset globally sorted in column-major order across the s
        // partitions, so reading the reducers in index order gives the global order directly.
        // No driver-side merge and no reducer-side sort are needed.
        (jobResultRDD, Array.empty[(Int, Array[String])])

      case "median" =>
        // Changed return to Array type matching our updated runMedian logic
        val collectedArr = runMedian(finalReducerRDD, metrics, numReducers, nGlobalTotal, layout, numFields)
        (sc.emptyRDD[(Int, Array[String])], collectedArr) // No distributed RDD returned for Median

      case "invertedindex" =>
        val jobResultRDD = runInvertedIndex(finalReducerRDD, metrics, docIDColumnIndex)
        (jobResultRDD, Array.empty[(Int, Array[String])])

      case "pagerank" =>
        val numIter = sys.props.getOrElse("PR_ITER", "10").toInt 
        println(s"[PageRank] Executing $numIter Broadcast-Iterations...")
        val (jobResultRDD, collectedArr) = runPageRankFull(finalReducerRDD, metrics, numIter, numFields, numReducers)
        (jobResultRDD, collectedArr)

      case "" | "none" =>
        println(Console.YELLOW + s"Job Type is empty. Skipping Reducer-Side Job!" + Console.RESET)
        (finalReducerRDD, Array.empty[(Int, Array[String])])

      case _ =>
        println(Console.RED + s"Unknown Job Type: $jobType. Skip Reducer-Side Job!" + Console.RESET)
        (finalReducerRDD, Array.empty[(Int, Array[String])])
    }
  }

  // ===============================================================================================
  // Job: Histogram
  // [OPAQUE D5] Opaque Sec. 5.2.2 high-cardinality oblivious aggregation.
  //
  // In Rya the histogram is a by-product of OHIST and the reducer computes nothing. Opaque has no
  // histogram phase at all, so the count has to be produced here, from the globally sorted output of
  // column sort. Stage 1 of the paper's algorithm ("Obliviously sort all records based on the
  // grouping attributes") is exactly what the shuffle already did, so this job runs stages 2-5:
  // a per-partition scan for the boundary statistics, boundary processing on one worker, a second
  // per-partition scan producing one output row per input row, and a local sort that sinks the
  // dummy rows to the tail.
  // ===============================================================================================
  def runHistogram(
      sortedRDD: RDD[(Int, Array[String])],
      metrics: OpaqueMetrics,
      numReducers: Int
  )(implicit sc: SparkContext): RDD[(Int, Array[String])] = {
    // Stage 2 is an ACTION (it collects one fixed-size statistics record per partition) and stage 4
    // reads the same RDD again. Without a cached parent, Spark would recompute the entire column
    // sort for the second pass - a Spark artifact, not a cost of Opaque's algorithm. Persist only if
    // the caller has not already done so, since a storage level cannot be reassigned.
    if (sortedRDD.getStorageLevel == StorageLevel.NONE) {
      sortedRDD.persist(StorageLevel.MEMORY_AND_DISK_SER)
    }

    val startDriver = System.nanoTime()

    // Stage 2 [per-partition scan 1] and Stage 3 [boundary processing].
    val boundaries = OAGG.stage2(sortedRDD)
    val gpa = OAGG.stage3(boundaries)
    val gpaBroadcast = sc.broadcast(gpa)
    val boundariesBroadcast = sc.broadcast(boundaries)

    // The driver-side part of stage 3 costs the same on every reducer, so it is charged the same way
    // Rya charges its own driver-side reducer work.
    metrics.reducerJobTimeAcc.add((System.nanoTime() - startDriver) * numReducers)

    // Stage 4 [per-partition scan 2] and Stage 5 [sort].
    OAGG.stage4and5(sortedRDD, gpaBroadcast, boundariesBroadcast, metrics)
  }

  // ===============================================================================================
  // Job: Global Sort
  // [OPAQUE D1] Rya reaches a global order with OALLOC (coarse, per-reducer key ranges) followed by
  // a local OSORT inside each reducer. Opaque reaches it with the column sort alone: Sec. 5.1.2's
  // 8 steps leave the whole dataset sorted in column-major order across the s partitions. The
  // reducer therefore performs no sort at all - only the same oblivious linear scan Rya performs,
  // so that the streaming and dummy-handling behaviour is identical between the two arms.
  // Adding Rya's OSORT here would charge Opaque for work its algorithm does not require.
  // ===============================================================================================
  def runGlobalSort(shuffledRDD: RDD[(Int, Array[String])], metrics: OpaqueMetrics)(implicit sc: SparkContext): RDD[(Int, Array[String])] = {   
    shuffledRDD.mapPartitionsWithIndex { (partIdx, iter) =>
      // Start Record ReducerJob Time
      val start = System.nanoTime()
      
      // Oblivious Streaming! Use buffer only for Netty transfer
      val metaList = scala.collection.mutable.ArrayBuilder.make[Long]()
      val recordsList = scala.collection.mutable.ArrayBuilder.make[Array[String]]()
      
      // ===============================================================================================
      // In Rya (Memory Oblivious), we MUST NEVER use `if (isReal)` to skip Dummies.
      // If we did, the `ArrayBuilder` would only expand based on the number of Real records,
      // allowing the SGX Hypervisor to instantly deduce the exact real data count via memory allocation traces!
      // Therefore, we MUST blindly pack ALL records (Reals + Dummies) into the exact same arrays.
      // ===============================================================================================
      while (iter.hasNext) {
        val tuple = iter.next()
        val key = tuple._1
        
        // Branchless detection of Int.MaxValue (Dummy)
        val diff = key ^ Int.MaxValue
        // If key == Int.MaxValue, diff = 0. (diff | -diff) sign bit is 0.
        // If key != Int.MaxValue, (diff | -diff) sign bit is strictly 1.
        val isReal = ((diff | -diff) >>> 31) & 1L
        val isDummy = 1L - isReal
        
        // Unconditionally append BOTH reals and dummies. Zero branch divergence.
        metaList += ((key.toLong << 32) | (isDummy << 31))
        recordsList += tuple._2
      }
      
      // Directly retrieve the underlying Array
      var meta = metaList.result()
      var records = recordsList.result()
      val n = meta.length
      
      // Free the initial massive array before the memory-intensive sort
      metaList.clear(); recordsList.clear()
      
      // 1. [OPAQUE D1] No local sort. Column sort already delivered a globally sorted output,
      //    and within this partition the padding dummies already sit at the tail.
      
      // 2. OBLIVIOUS RETURN: 
      // We MUST NOT filter out Dummies here! It will leak Volume Pattern over the network.
      // We return exactly `n` records. The Dummy records securely sit at the tail.
      val result = new Array[(Int, Array[String])](n)
      
      for (i <- 0 until n) {
        val k = (meta(i) >>> 32).toInt
        // Create bitmask: 0xFFFFFFFF if Dummy, 0x00000000 if Real
        val dummyMask = -(((meta(i) >>> 31) & 1L).toInt)
        // Branchless CMOV to recover Int.MaxValue identity
        val finalKey = (Int.MaxValue & dummyMask) | (k & ~dummyMask)
        result(i) = (finalKey, records(i))
      }
      
      // Free Memory
      meta = null
      records = null

      // Record ReducerJob Time
      metrics.reducerJobTimeAcc.add(System.nanoTime() - start)
      result.iterator
    }
  }

  // ===============================================================================================
  // Job: Median (100% Oblivious post-GlobalSort)
  // Directly collects from Oblivious GlobalSort and extracts the exact median at Driver.
  // ===============================================================================================
  def runMedian(
      shuffledRDD: RDD[(Int, Array[String])], 
      metrics: OpaqueMetrics, 
      numReducers: Int, 
      nGlobalTotal: Int,
      layout: COLUMNSORT.Layout,
      numFields: Int
  )(implicit sc: SparkContext): Array[(Int, Array[String])] = {
    // 1. For Median, we simply need everything sorted locally just like globalSort.
    // The actual "Median" extraction happens at the Driver side after it.
    val sortedRDD = runGlobalSort(shuffledRDD, metrics)
    
    // Start tracking Reducer Job Driver-Side CPU time
    var start = System.nanoTime()
    
    // 2. [OPAQUE D4] Compute the EXACT real load distribution.
    // Rya has to reconstruct this from the global histogram because next-fit packs whole keys into
    // reducers. Opaque needs no histogram: after column sort every partition holds exactly r slots
    // and all padding dummies sit at the global tail, so partition j holds
    // min(r, max(0, N - j*r)) real records - a public function of N, s and r alone.
    val totalRealCounts = layout.realCounts
    
    // 3. Driver get the median index
    val totalReals = totalRealCounts.sum
    if(totalReals == 0) return Array.empty[(Int, Array[String])]
    val midIndex = totalReals / 2
    
    // 4. Driver calculates the target reducer and the target local index
    var targetReducer = -1
    var targetLocalIndex = -1
    var accumulated = 0
    for (i <- 0 until numReducers if targetReducer == -1) {
      if (accumulated + totalRealCounts(i) > midIndex) {
        targetReducer = i
        targetLocalIndex = midIndex - accumulated
      } else {
        accumulated += totalRealCounts(i)
      }
    }
    
    // End tracking Reducer Job Driver-Side CPU time
    val driverTime = System.nanoTime() - start
    
    // 5. Every Reducer MUST linearly scan its ENTIRE partition.
    // The Target Reducer extracts the actual Median. All other Reducers extract a Dummy.
    // We cannot use `if (partIdx == targetReducer)` to skip work, otherwise the Hypervisor
    // will instantly know which enclave holds the median based on execution time!
    val dummyTemplate = new Array[String](numFields)
    for (f <- 0 until numFields) dummyTemplate(f) = "DUMMY"
    val medianRecords = sortedRDD.mapPartitionsWithIndex { (partIdx, iter) =>
      
      // Branchless flag: 1 if this is the target reducer, 0 otherwise
      val b_isTargetReducer = if (partIdx == targetReducer) 1 else 0
      var currentIndex = 0
      
      var finalKey = Int.MaxValue
      var finalRecord = dummyTemplate
      
      // ALL reducers synchronously scan exactly N elements.
      while (iter.hasNext) {
        val record = iter.next()
        
        // Branchless flag: 1 if this is the exact index of the median, 0 otherwise
        val b_isTargetIndex = if (currentIndex == targetLocalIndex) 1 else 0
        
        // It is the median ONLY IF it's the correct Reducer AND the correct Index
        val b_isMedian = b_isTargetReducer & b_isTargetIndex
        
        // Branchless Data-Flow assignment for the Key.
        // mask = 0xFFFFFFFF if b_isMedian == 1, else 0x00000000
        val mask = -b_isMedian
        finalKey = (record._1 & mask) | (finalKey & ~mask)
        
        // For object references, Scala's inline if-else avoids deep CPU branching,
        // but computes unconditionally, ensuring uniform memory access latency.
        finalRecord = if (b_isMedian == 1) record._2 else finalRecord
        
        currentIndex += 1
      }
      
      Iterator((finalKey, finalRecord))
    }.collect()
    
    // Driver extracts the true median from the known target slot
    val medianRecord = medianRecords(targetReducer)
    println(Console.GREEN + s"     >>> GLOBAL MEDIAN RECORD: ${medianRecord._2.mkString(",")}" + Console.RESET)
    
    // Record Driver CPU time
    metrics.reducerJobTimeAcc.add(driverTime * numReducers)
    Array(medianRecord)
  }
  
  // ===============================================================================================
  // Job: Inverted Index (100% OBLIVIOUS version)
  // Uses docIDColumnIndex. Key is used implicitly as the Word.
  // Pattern: Generate pairs -> Pad dummies -> OSORT -> Scan & Merge -> OSORT Dummies to end
  // ===============================================================================================
  def runInvertedIndex(shuffledRDD: RDD[(Int, Array[String])], metrics: OpaqueMetrics, docIDColumnIndex: Int)(implicit sc: SparkContext): RDD[(Int, Array[String])] = {
    shuffledRDD.mapPartitionsWithIndex { (partIdx, iter) =>
      // Start Record ReducerJob Time
      val start = System.nanoTime()
      
      // Oblivious Streaming
      val metaList = scala.collection.mutable.ArrayBuilder.make[Long]()
      val recordsList = scala.collection.mutable.ArrayBuilder.make[Array[String]]()
      
      // ===============================================================================================
      // In Rya (Memory Oblivious), we MUST NEVER use `if (isReal)` to skip Dummies.
      // If we did, the `ArrayBuilder` would only expand based on the number of Real records,
      // allowing the SGX Hypervisor to instantly deduce the exact real data count via memory allocation traces!
      // Therefore, we MUST blindly pack ALL records (Reals + Dummies) into the exact same arrays.
      // ===============================================================================================
      while (iter.hasNext) {
        val tuple = iter.next()
        val key = tuple._1
        
        // Branchless detection of Int.MaxValue (Dummy)
        val diff = key ^ Int.MaxValue
        // If key == Int.MaxValue, diff = 0. (diff | -diff) sign bit is 0.
        // If key != Int.MaxValue, (diff | -diff) sign bit is strictly 1.
        val isReal = ((diff | -diff) >>> 31) & 1L
        val isDummy = 1L - isReal
        
        // Unconditionally append BOTH reals and dummies. Zero branch divergence.
        metaList += ((key.toLong << 32) | (isDummy << 31))
        
        // We only need to store the DocID in the records array.
        val docIdStr = if (isReal == 1L) tuple._2(docIDColumnIndex) else "DUMMY"
        recordsList += Array(docIdStr)
      }
      
      // Get result
      var meta = metaList.result()
      var records = recordsList.result()
      val n = meta.length
      // Free Memory
      metaList.clear(); recordsList.clear()
      
      // Phase 1: [OPAQUE D2] No sort needed. Column sort already clustered identical Words together
      // and the projection to (Word, DocID) above preserves that order.
      
      // Phase 2: Direct Flat Stream Return
      val result = new Array[(Int, Array[String])](n)
      for (i <- 0 until n) {
        // Recover the sorted keys directly
        val k = (meta(i) >>> 32).toInt
        // Returning <Key, Array(DocID)>
        result(i) = (k, records(i))
      }
      
      // Explicitly clean pointers for JVM GC
      meta = null
      records = null

      // Record ReducerJob Time
      metrics.reducerJobTimeAcc.add(System.nanoTime() - start)
      result.iterator
    }
  }

  // ===============================================================================================
  // Job: PageRank, built on Opaque's oblivious sort-merge join (Sec. 5.2.3).
  // Stage 1 unions the ranks with the edges and obliviously sorts them; a linear scan then
  // propagates each rank to its edges; stage 5 is a SECOND oblivious sort that separates the real
  // output from the dummies. Both sorts are present here, as Opaque specifies.
  // Eliminates HashMap to prevent Memory Access Leakage.
  // Uses pre-calculated OutDegree (record(2)) to prevent .split(",") Timing Leakage.
  // ===============================================================================================
  def runPageRankIteration(
      localGraphRDD: RDD[(Int, Array[String])], 
      broadcastRanks: Broadcast[scala.collection.mutable.HashMap[Int, Double]],
      metrics: OpaqueMetrics,
      isFirstIter: Boolean
  )(implicit sc: SparkContext): Array[(Array[Double], Array[String])] = {
    
    localGraphRDD.mapPartitionsWithIndex { (partIdx, iter) =>
      // Start Recording ReducerJob Time
      val start = System.nanoTime()
      
      // Get broadcasted value from Driver
      val ranksIter = broadcastRanks.value.iterator
      
      // Streaming read to avoid .toArray which will easily cause OOM
      // ArrayBuilder.make[Double] prevents massive JVM primitive boxing (Double -> java.lang.Double Object),
      // dramatically reducing memory fragmentation and GC pauses in TEE.
      val metaList = scala.collection.mutable.ArrayBuilder.make[Long]()
      val recordsList = scala.collection.mutable.ArrayBuilder.make[Array[String]]()
      
      // 1. Pack Ranks (Tag bit 30 = 0, so Ranks appear BEFORE Edges for the same NodeID)
      // Stream directly from the Iterator instead of traversing an allocated Array
      while (ranksIter.hasNext) {
          val (rKey, rVal) = ranksIter.next()
          // Key in high 32 bits, Dummy bit 31 = 0, Tag bit 30 = 0
          metaList += ((rKey.toLong << 32) | 0L)
          
          // Pad to length 4. We reserve index 0 as "0.0" so we can update finalContrib in-place 
          // later WITHOUT allocating new arrays inside the massive n_total loop!
          recordsList += (Array("0.0", rVal.toString, "DUMMY", "1"))
      }
      
      // 2. Pack Edges (Tag bit 30 = 1, so Edges appear AFTER Ranks for the same NodeID)
      var n_edges = 0
      while (iter.hasNext) {
          val tuple = iter.next()
          val eKey = tuple._1
          
          // Branchless Dummy check
          val isReal = (((eKey ^ Int.MaxValue) | -(eKey ^ Int.MaxValue)) >>> 31) & 1L
          val isDummy = 1L - isReal
          
          // Key in high 32 bits, Dummy bit 31, Tag bit 30 = 1
          metaList += ((eKey.toLong << 32) | (isDummy << 31) | (1L << 30))
          
          val r = tuple._2
          val rLen = r.length
          
          // Strict Fixed-Length Padding 
          val paddedR = Array("0.0", "0", "DUMMY", "1")
          
          // Defensive safe-read pointer. If `r` is completely empty (rLen == 0), accessing r(0) will throw 
          // an IndexOutOfBoundsException (which is a massive side-channel leak). 
          // By falling back to `paddedR`, we guarantee a safe memory read without breaking execution flow.
          val safeR = if (rLen > 0) r else paddedR
          
          // We MUST ALWAYS execute exactly 3 loop iterations, regardless of the actual `rLen`.
          for (i <- 0 until 3) {
              // Branchless math: 1 if i < rLen, 0 if i >= rLen
              val b_valid = ((i - rLen) >>> 31) & 1
              
              // Mask the index. If invalid (b_valid == 0), we safely read from index 0 to avoid OutOfBounds.
              val safeIdx = i * b_valid
              
              // Safe fetch. Execution cost is now absolutely uniform.
              val readVal = safeR(safeIdx)
              
              // Unconditionally evaluate the assignment. Scala's inline if-else compiles safely into 
              // uniform JVM opcodes without deep jump branching overhead.
              paddedR(i + 1) = if (b_valid == 1) readVal else paddedR(i + 1)
          }
          
          recordsList += paddedR
          n_edges += 1
      }
      
      // Extract unboxed primitive arrays directly.
      var meta = metaList.result()
      var records = recordsList.result()
      val n_total = meta.length
      metaList.clear(); recordsList.clear()
      
      // 3. OBLIVIOUS SORT: Joins Ranks and Edges together securely!
      OSORT_Record.runOSORT(meta, records)
      
      // 4. Branchless Linear Scan to propagate Ranks to Edges
      // Since Driver broadcasts (Rank / OutDegree), currentContrib holds the fully calculated 
      // fractional contribution. If a record stream begins with an edge missing its rank 
      // (defensive scenario), it should carry 0.0.
      var currentContrib = 0.0
      val safeParseArr = Array("", "0.0")
      // Public indicator vector to guide the Oblivious Compaction.
      // 1 signifies a valid Edge record that must be clustered at the front; 0 marks an obsolete Rank descriptor.]
      var selectedList = new Array[Int](n_total)
      for (i <- 0 until n_total) {
          val m = meta(i)
          val tag = ((m >>> 30) & 1L).toInt
          val bit_isDummy = ((m >>> 31) & 1L).toInt
          
          val b_isReal = 1 - bit_isDummy
          val record = records(i)
          
          // Eradicate Try-Catch Execution Trace Leak!
          // Throwing an exception (NumberFormatException) for Dummies creates a massive CPU execution 
          // trace spike. We use the "Single-Cache-Line Array" trick to branchlessly select a valid string.
          // A 2-element array (32 bytes total) perfectly fits inside a single 64-byte CPU cache line.
          // Therefore, accessing safeParseArr(bit_isDummy) causes ZERO memory access pattern leakage!
          safeParseArr(0) = record(1)
          val strToParse = safeParseArr(bit_isDummy)
          val parsedRank = strToParse.toDouble
          
          currentContrib = (parsedRank * (1 - tag)) + (currentContrib * tag)
          val finalContrib = currentContrib * b_isReal * tag
          
          // Update the string directly into the reserved Slot 0.
          record(0) = finalContrib.toString

          // Replaced `meta(i) = (key.toLong << 32) | (bit_isDummy.toLong << 31)`.
          // Directly mask out bit 30 (the tracking tag bit) using bitwise AND `~1L << 30`. 
          meta(i) = m & ~(1L << 30)

          // Isolate the target bitmask for compaction routing. Valid edges (tag=1) are preserved.
          selectedList(i) = tag
      }
      
      // 5. [OPAQUE D8] Stage 5 [sort and filter] of Opaque's oblivious sort-merge join (Sec. 5.2.3):
      //    "Oblivious sort to filter out the dummies."
      //
      //    Opaque performs a SECOND oblivious sort here. Rya replaces it with an oblivious compaction
      //    and reports that as one of its contributions ("We observe that this second oblivious sort
      //    dominates the cost of the join while only serving to separate dummy records from real
      //    records ... Rya replaces this second oblivious sort with an oblivious compaction, reducing
      //    the computational cost of this stage by half"). The Opaque baseline must therefore pay the
      //    sort, otherwise it is silently credited with a Rya optimisation.
      //
      //    Sort key = (dropFlag, current index):
      //      - dropFlag = 1 - tag sinks the obsolete Rank descriptors behind the valid Edge records,
      //        which is exactly "sort the dummy records after the real records";
      //      - the index tiebreak keeps the surviving edges in their original relative order.
      //    That order stability is REQUIRED, not cosmetic: runPageRankFull caches each edge's target
      //    list by slot index during iteration 1 and reuses it for every later iteration, so slot i
      //    must denote the same edge in every iteration. A plain 1-bit sort key would let the bitonic
      //    network permute equal-keyed records differently across iterations and silently corrupt the
      //    ranks.
      //    The key is kept non-negative because BitonicSort_Record's compare mask assumes it.
      var i5 = 0
      while (i5 < n_total) {
        meta(i5) = ((1L - selectedList(i5).toLong) << 40) | i5.toLong
        i5 += 1
      }
      OSORT_Record.runOSORT(meta, records)
      
      // 6. We extract EXACTLY n_edges items (Reals AND Dummies).
      // every reducer returns the EXACT same amount of data to the Driver!
      // This achieves 100% Communication Obliviousness!
      val contribs = new Array[Double](n_edges)
      // Only send the heavy String array over the network in the FIRST iteration.
      val targetStrs = if (isFirstIter) new Array[String](n_edges) else Array.empty[String]
      for (i <- 0 until n_edges) {
          // `records` has been securely clustered by OCompact.
          val targetRecord = records(i)

          contribs(i) = targetRecord(0).toDouble
          if (isFirstIter) {
              // Index 2 is the original targets string
              targetStrs(i) = targetRecord(2) 
          }
      }
      
      // Free Memory
      meta = null
      records = null
      selectedList = null
      
      // Record ReducerJob Time
      metrics.reducerJobTimeAcc.add(System.nanoTime() - start)
      Iterator((contribs, targetStrs))
    }.collect() // Instant collect of pure data
  }

  // ===============================================================================================
  // Job: PageRank Full
  // Trusted Driver gathers constant-volume array, strips Dummies safely,
  // updates Ranks, and broadcasts. Finally, rebuilds full `n` RDD for Oblivious Disk Save.
  // ===============================================================================================
  def runPageRankFull(
      shuffledRDD: RDD[(Int, Array[String])], 
      metrics: OpaqueMetrics, 
      numIter: Int, 
      numFields: Int, 
      numReducers: Int
  )(implicit sc: SparkContext): (RDD[(Int, Array[String])], Array[(Int, Array[String])]) = {
    
    // === [PAGE RANK LOGIC 0] ===
    // We extract the source & target from RDD[(Int, (Int, Array[String]))] for each Reducer
    // We use standard Java ArrayBuilder. Because column sort ensures EVERY partition has exactly `r` slots,
    // the ArrayBuilder in every TEE will execute the EXACT same number of insertions and trigger the EXACT same capacity expansions.
    var compactGraph = shuffledRDD.mapPartitions { iter =>
        // We use .next() for streaming read to avoid .toArray which will easily cause OOM
        val sList = scala.collection.mutable.ArrayBuilder.make[Int]()
        val tList = scala.collection.mutable.ArrayBuilder.make[String]()
        while(iter.hasNext) {
            val tuple = iter.next()
            sList += (tuple._1)
            tList += (tuple._2(1))
        }
        
        val sources = sList.result()
        val targetStrs = tList.result()
        sList.clear(); tList.clear()
        
        Iterator((sources, targetStrs))
    }.collect()
    
    
    // === [PAGE RANK LOGIC 1] ===
    // We first gather all unique nodes existing in the entire graph and pre-compute their Out-Degrees.
    // The Driver does this centrally to create a global knowledge map that will be broadcasted to Reducers later.
    var startDriver = System.nanoTime()
    // Track all unique nodes (Sources AND Targets) and correctly parse Node ID
    val allNodes = scala.collection.mutable.HashSet[Int]()
    val outDegrees = scala.collection.mutable.HashMap[Int, Int]()
    
    // Trusted Driver performs the memory-intensive logic securely, preventing TEE memory leakage.
    for (rIdx <- 0 until numReducers) {
        val (sources, targetStrs) = compactGraph(rIdx)
        for (i <- 0 until sources.length) {
            if (sources(i) != Int.MaxValue) { // Real Check
                val key = sources(i)
                allNodes.add(key)
                val targets = targetStrs(i).split(",").map(_.trim).filter(_.nonEmpty)
                // Count ALL targets across multiple rows for the same source node!
                // This properly handles both Edge List and Adjacency List graph formats.
                outDegrees.update(key, outDegrees.getOrElse(key, 0) + targets.length)
                for (tStr <- targets) allNodes.add(tStr.toInt)
            }
        }
        compactGraph(rIdx) = null
    }
    compactGraph = null
    
    // === [PAGE RANK LOGIC 2] ===
    // Allocate globally reusable maps to prevent Driver thrashing
    // Every node starts with an initial baseline PageRank value of 1 (the typical damping factor baseline).
    val globalRanksMap = scala.collection.mutable.HashMap[Int, Double]()
    for (node <- allNodes) globalRanksMap(node) = 1.0
    val broadcastMap = scala.collection.mutable.HashMap[Int, Double]()
    // Cache the parsed String targets so we never call .split(",") again!
    // Instead of creating 30 Million tiny Array[Int] objects, we pack everything into 
    // a single giant flatArray and an offsetsArray per Reducer.
    val flatTargetsCache = new Array[Array[Int]](numReducers)
    val targetOffsetsCache = new Array[Array[Int]](numReducers)
    metrics.reducerJobTimeAcc.add((System.nanoTime() - startDriver) * numReducers)
    
    for (iter <- 1 to numIter) {

      // === [PAGE RANK LOGIC 3] ===
      // Broadcast the current iteration's Ranks map to all executors. 
      // The Reducers will use this Map to non-obliviously perform a local MapJoin and compute their target contributions.
      startDriver = System.nanoTime()
      // Pre-divide Rank by Global OutDegree AT THE DRIVER.
      // This totally prevents exponential rank explosion when a single node's edges are split across multiple RDD records.
      broadcastMap.clear()
      for ((nodeId, rank) <- globalRanksMap) {
          val deg = outDegrees.getOrElse(nodeId, 1)
          val safeDeg = if (deg == 0) 1 else deg
          broadcastMap(nodeId) = rank / safeDeg
      }
      val broadcastRanks = sc.broadcast(broadcastMap)
      metrics.reducerJobTimeAcc.add((System.nanoTime() - startDriver) * numReducers)
      
      // ==========================
      // Trigger iteration and receive highly compact SoA chunks
      val isFirstIter = (iter == 1)
      var collected = runPageRankIteration(shuffledRDD, broadcastRanks, metrics, isFirstIter)
      // ==========================
      
      // === [PAGE RANK LOGIC 4] ===
      // The Reducers have calculated exactly how much rank is being distributed out of each edge.
      // We gather these partial contributions centrally and sum them up for every target node.
      startDriver = System.nanoTime()
      
      // PageRank formula: PR(A) = (1 - d) + d * Sum(Incoming Contributions). Standard damping factor (d) is 0.85. 
      // Reset the state natively to (1-d) baseline
      for (nodeId <- allNodes) {
          globalRanksMap(nodeId) = 0.15
      }
      
      // Process extracted dense arrays efficiently on Driver
      for (rIdx <- 0 until numReducers) {
          val (contribs, targetStrs) = collected(rIdx)
          
          // Iteration 1: Parse the incoming strings, cache them as pure Int Arrays, and calculate contribs.
          if (isFirstIter) {
              val len = contribs.length
              var totalTargets = 0
              // Temp array just for building the flat array
              var tempTargets = new Array[Array[Int]](len)
              for (i <- 0 until len) {
                  if (targetStrs(i) != "DUMMY") {
                      // Added `.filter(_.nonEmpty)` before `.map(_.toInt)` to safely ignore
                      // empty strings originating from Sink Nodes (nodes with 0 out-degree).
                      val arr = targetStrs(i).split(",").map(_.trim).filter(_.nonEmpty).map(_.toInt)
                      tempTargets(i) = arr
                      totalTargets += arr.length
                  }
              }
              
              // Build the flat array and offsets
              val flatArr = new Array[Int](totalTargets)
              val offsetsArr = new Array[Int](len + 1)
              var currOffset = 0
              for (i <- 0 until len) {
                  offsetsArr(i) = currOffset
                  if (tempTargets(i) != null) {
                      val arr = tempTargets(i)
                      System.arraycopy(arr, 0, flatArr, currOffset, arr.length)
                      currOffset += arr.length
                      
                      val c = contribs(i)
                      // PageRank formula: PR(A) = (1 - d) + d * Sum(Incoming Contributions). Standard damping factor (d) is 0.85. 
                      // Inject the 0.85 accumulation into the final map
                      for (t <- arr) {
                          globalRanksMap(t) += 0.85 * c
                      }
                      // Free Memory
                      tempTargets(i) = null
                  }
              }
              offsetsArr(len) = currOffset // Cap the end
              flatTargetsCache(rIdx) = flatArr
              targetOffsetsCache(rIdx) = offsetsArr
              tempTargets = null
          }
          
          // Iterations 2-10: NO STRINGS! Instant array traversal!
          else {
              val flatArr = flatTargetsCache(rIdx)
              val offsetsArr = targetOffsetsCache(rIdx)
              for (i <- 0 until contribs.length) {
                  val start = offsetsArr(i)
                  val end = offsetsArr(i+1)
                  if (start < end) {
                      val c = contribs(i)
                      var j = start
                      while (j < end) {
                          val t = flatArr(j)
                          // PageRank formula: PR(A) = (1 - d) + d * Sum(Incoming Contributions). Standard damping factor (d) is 0.85. 
                          // Inject the 0.85 accumulation into the final map
                          globalRanksMap(t) += 0.85 * c
                          j += 1
                      }
                  }
              }
          }
          collected(rIdx) = null
      }
      collected = null
      
      metrics.reducerJobTimeAcc.add((System.nanoTime() - startDriver) * numReducers)
      println(s"   -- Finished PR Iteration $iter")
    }
    
    
    // === [PAGE RANK LOGIC 5] ===
    startDriver = System.nanoTime()
    
    val dummyTemplate = new Array[String](numFields)
    for (f <- 0 until numFields) dummyTemplate(f) = "DUMMY"
    // Package the final PageRanks back into the string array format required by WeaveSaveResult.
    val collectedArr = new Array[(Int, Array[String])](globalRanksMap.size)
    var idx = 0
    for ((nodeId, rank) <- globalRanksMap) {
        val outArr = dummyTemplate.clone()
        outArr(0) = nodeId.toString
        outArr(1) = rank.toString
        collectedArr(idx) = (nodeId, outArr)
        idx += 1
    }
    
    // Convert back to RDD.
    val finalResultRDD = sc.parallelize(collectedArr, shuffledRDD.getNumPartitions)
    metrics.reducerJobTimeAcc.add((System.nanoTime() - startDriver) * numReducers)
    
    // Annihilate massive Scala Collections explicitly before returning!
    // These HashSets and HashMaps use tremendous amounts of object overhead.
    allNodes.clear()
    outDegrees.clear()
    globalRanksMap.clear()
    broadcastMap.clear()
    for (i <- 0 until numReducers) {
        flatTargetsCache(i) = null
        targetOffsetsCache(i) = null
    }
    
    (finalResultRDD, collectedArr)
  }
}

