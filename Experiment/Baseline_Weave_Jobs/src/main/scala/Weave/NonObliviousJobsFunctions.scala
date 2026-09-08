package Weave

// JavaConverters to seamlessly chain Java ArrayLists as Scala Iterators
import scala.collection.JavaConverters._
// Spark dependencies
import org.apache.spark.rdd.RDD
import org.apache.spark.SparkContext
import org.apache.spark.broadcast.Broadcast
// StorageLevel for memory optimization
import org.apache.spark.storage.StorageLevel

// Contains all Non-Oblivious Reducer-Side specific MapReduce jobs adapted for Weave
object NonObliviousJobsFunctions {

  // ===============================================================================================
  // Dispatcher to execute Reducer Job and return (RDD[Tuple], Array[Tuple])
  // ===============================================================================================
  def runReducerJob(
      jobType: String,
      finalReducerRDD: RDD[(Int, Array[String])],
      metrics: WeaveMetrics,
      numReducers: Int,
      docIDColumnIndex: Int,
      numFields: Int,
      nGlobalTotal: Int,
      globalHistogram: scala.collection.Map[Int, Int],
      alpha: Double,
      delta: Double
  )(implicit sc: SparkContext): (RDD[(Int, Array[String])], Array[(Int, Array[String])]) = {
    jobType.toLowerCase match {
    
      case "histogram" =>
        val jobResultRDD = runHistogram(finalReducerRDD, metrics)
        
        // ====================================================
        var collectedRaw = jobResultRDD.collect()
        // Record Driver Time for global histogram aggregation!
        val startDriver = System.nanoTime()
        
        // Driver aggregates strictly to ensure no keys were split across Reducers by accident
        val globalCounts = scala.collection.mutable.HashMap[Int, Int]().withDefaultValue(0)
        for (tuple <- collectedRaw) {
            if (tuple._1 != Int.MaxValue) { // Only process Reals
                globalCounts(tuple._1) += tuple._2(1).toInt
            }
        }
        collectedRaw = null
        
        val finalCollectedArr = globalCounts.map { case (k, v) =>
             (k, Array(k.toString, v.toString))
        }.toArray
        globalCounts.clear()
        
        metrics.reducerJobTimeAcc.add((System.nanoTime() - startDriver) * numReducers)
        (jobResultRDD, finalCollectedArr)
        // ====================================================
    
      case "globalsort" =>
        val jobResultRDD = runGlobalSort(finalReducerRDD, metrics, numReducers)
        // Since Weave Next-Fit assigns smaller keys to smaller Reducer IDs, the collected array 
        // is NATURALLY globally sorted (If beta = 1!!). No driver-side merge is mathematically needed.
        (jobResultRDD, Array.empty[(Int, Array[String])])

      case "median" =>
        val collectedArr = runMedian(finalReducerRDD, metrics, numReducers, nGlobalTotal, globalHistogram, alpha, delta, numFields)
        (sc.emptyRDD[(Int, Array[String])], collectedArr) // No distributed RDD returned for Median

      case "invertedindex" =>
        val jobResultRDD = runInvertedIndex(finalReducerRDD, metrics, docIDColumnIndex, numFields)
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
  // ===============================================================================================
  def runHistogram(shuffledRDD: RDD[(Int, Array[String])], metrics: WeaveMetrics)(implicit sc: SparkContext): RDD[(Int, Array[String])] = {
    shuffledRDD.mapPartitions { iter =>
      // Start tracking Reducer Job CPU time
      val start = System.nanoTime()
      
      var n = 0
      // Use the integer Key (`tuple._1`)
      val countsMap = scala.collection.mutable.HashMap[Int, Int]().withDefaultValue(0)
      
      while (iter.hasNext) {
        val record = iter.next()
        n += 1
        // Only Reals are counted. Dummies are ignored here. Use Int.MaxValue to filter Dummies!
        if (record._1 != Int.MaxValue) {
           countsMap(record._1) += 1
        }
      }
      
      val resultArr = new Array[(Int, Array[String])](n)
      var writeIdx = 0
      
      // Volume Pattern Protection
      // We MUST return exactly 'n' records. If we compressed 100 duplicate keys into 1 record,
      // we must pad 99 extra Dummies to mask the exact compression ratio from the adversary!
      for ((key, count) <- countsMap) {
        resultArr(writeIdx) = (key, Array(key.toString, count.toString))
        writeIdx += 1
      }
      countsMap.clear()
      
      // Pad ALL remaining slots up to 'n' with Dummies!
      val dummyRecordTemplate = Array("DUMMY", "DUMMY")
      val paddingNeeded = n - writeIdx
      for (_ <- 0 until paddingNeeded) {
        // Int.MaxValue is used historically in Weave's Histogram dummies
        resultArr(writeIdx) = (Int.MaxValue, dummyRecordTemplate)
        writeIdx += 1
      }
      
      // End tracking Reducer Job CPU time
      metrics.reducerJobTimeAcc.add(System.nanoTime() - start)
      resultArr.iterator
    }
  }
  
  // ===============================================================================================
  // Job: Global Sort (Non-Oblivious Native Fast Sort) (Make Sure beta=1 in this case!!)
  // Weave's Balanced-Shuffle inherently assigns keys to reducers in a sorted manner 
  // (because of the sorted keys traversal from Next-Fit Strategy).
  // Therefore, we only need to remove dummies and locally sort within each partition.
  // ===============================================================================================
  def runGlobalSort(shuffledRDD: RDD[(Int, Array[String])], metrics: WeaveMetrics, numReducers: Int)(implicit sc: SparkContext): RDD[(Int, Array[String])] = {
    shuffledRDD.mapPartitions { iter =>
      // Start tracking Reducer Job CPU time
      val start = System.nanoTime() 
      
      // Struct of Arrays (SoA) Initialization:
      // We separate the Integer keys and String arrays into parallel primitive builders.
      var keysBuilder = scala.collection.mutable.ArrayBuilder.make[Int]()
      var recordsBuilder = scala.collection.mutable.ArrayBuilder.make[Array[String]]()
      // Dummies are temporarily segregated
      // In Weave, memory access patterns inside the executor are considered safe. 
      // We only need to protect the final network/disk I/O volume.
      var dummiesBuilder = scala.collection.mutable.ArrayBuilder.make[(Int, Array[String])]()
      
      // Stream through the partition and rigidly classify Reals vs. Dummies.
      while (iter.hasNext) {
        val record = iter.next()
        if (record._1 != Int.MaxValue) { // It is a Real record
            keysBuilder += record._1
            recordsBuilder += record._2
        } else { // It is a Dummy record
            dummiesBuilder += record
        }
      }
      
      // Materialize the builders into raw, contiguous memory arrays.
      val keys = keysBuilder.result()
      val records = recordsBuilder.result()
      val dummiesArr = dummiesBuilder.result()
      // Free Memory
      keysBuilder.clear(); recordsBuilder.clear(); dummiesBuilder.clear()
      keysBuilder = null; recordsBuilder = null; dummiesBuilder = null
      
      // In-Place Parallel QuickSort for SoA:
      // This function sorts the 'keys' array and identically mirrors every swap 
      // in the 'records' array. It completely avoids Scala's implicit Ordering overhead.
      class ParallelSorter {
          def sort(left: Int, right: Int): Unit = {
            if (left < right) {
              val pivot = keys(left + (right - left) / 2)
              var i = left
              var j = right
              while (i <= j) {
                while (keys(i) < pivot) i += 1
                while (keys(j) > pivot) j -= 1
                if (i <= j) {
                  // Swap both the Key and the Record simultaneously
                  val tempK = keys(i); keys(i) = keys(j); keys(j) = tempK
                  val tempR = records(i); records(i) = records(j); records(j) = tempR
                  i += 1
                  j -= 1
                }
              }
              if (left < j) sort(left, j)
              if (i < right) sort(i, right)
            }
          }
      }
      
      // Execute the native sort strictly on the real data bounds.
      if (keys.length > 1) {
          new ParallelSorter().sort(0, keys.length - 1)
      }

      // VOLUME PATTERN PROTECTION:
      // We sum the exact length of Reals and Dummies to reconstruct the original partition size.
      // The adversary observing the output will see identical data volumes across all reducers.
      val totalSize = keys.length + dummiesArr.length
      val resultArr = new Array[(Int, Array[String])](totalSize)
      
      // Recombine Reals: Place all newly sorted Real records at the front of the array.
      for (i <- 0 until keys.length) {
          resultArr(i) = (keys(i), records(i))
      }
      
      // Recombine Dummies: Bulk-copy all Dummy records precisely at the tail end.
      System.arraycopy(dummiesArr, 0, resultArr, keys.length, dummiesArr.length)
      
      // End tracking Reducer Job CPU time.
      metrics.reducerJobTimeAcc.add(System.nanoTime() - start)
      resultArr.iterator
    }
  }
  
  // ===============================================================================================
  // Job: Median
  // ===============================================================================================
  def runMedian(
      shuffledRDD: RDD[(Int, Array[String])], 
      metrics: WeaveMetrics, 
      numReducers: Int, 
      nGlobalTotal: Int, 
      globalHistogram: scala.collection.Map[Int, Int], 
      alpha: Double, 
      delta: Double,
      numFields: Int
  )(implicit sc: SparkContext): Array[(Int, Array[String])] = {
    // 1. For Median, we simply need everything sorted locally just like globalSort.
    // The actual "Median" extraction happens at the Driver side after it.
    val sortedRDD = runGlobalSort(shuffledRDD, metrics, numReducers)
    
    // Start tracking Reducer Job Driver-Side CPU time
    var start = System.nanoTime()
    
    // 2. Compute EXACT real load distribution!
    // Since Beta = 1 for Median, `globalHistogram` represents the absolute exact dataset frequencies.
    val nr_global_target_driver = math.ceil((1.0 + delta) * alpha * nGlobalTotal / numReducers).toInt
    val (_, _, totalRealCounts) = WeaveProtocol.computeWeaveNextFitStrategy(
      globalHistogram, numReducers, nr_global_target_driver
    )
    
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

    // 5. Every Reducer returns exactly 1 record.
    // The Target Reducer returns the actual Median. All other Reducers return a Dummy.
    // This strictly hides WHICH reducer held the median from the network adversary!
    val dummyTemplate = new Array[String](numFields)
    for (f <- 0 until numFields) dummyTemplate(f) = "DUMMY"
    val medianRecords = sortedRDD.mapPartitionsWithIndex { (partIdx, iter) =>
      var targetRecord: (Int, Array[String]) = null

      if (partIdx == targetReducer) {
        var currentIndex = 0
        // COMMUNICATION OBLIVIOUS CONSTRAINT: We MUST drain the iterator completely.
        // If we break early, Netty shuts down the network socket, leaking the execution footprint to the network adversary.
        while (iter.hasNext) {
          val record = iter.next()
          if (currentIndex == targetLocalIndex) {
               targetRecord = record
          }
          currentIndex += 1
        }
        Iterator(if (targetRecord != null) targetRecord else (Int.MaxValue, dummyTemplate))
      } else {
        // Non-target partitions drain the stream unconditionally to generate matching network volume matrices
        while (iter.hasNext) {
          iter.next()
        }
        Iterator((Int.MaxValue, dummyTemplate))
      }
    }.collect()
    
    // Driver extracts the true median from the known target slot
    val medianRecord = medianRecords(targetReducer)
    println(Console.GREEN + s"     >>> GLOBAL MEDIAN RECORD: ${medianRecord._2.mkString(",")}" + Console.RESET)
    
    // End tracking Reducer Job Driver-Side CPU time
    metrics.reducerJobTimeAcc.add(driverTime * numReducers)
    Array(medianRecord)
  }
  
  // ===============================================================================================
  // Job: Inverted Index (Non-Oblivious Fast String Builder)
  // Weave routed it by hash(word).
  // ===============================================================================================
  def runInvertedIndex(shuffledRDD: RDD[(Int, Array[String])], metrics: WeaveMetrics, docIDColumnIndex: Int, numFields: Int)(implicit sc: SparkContext): RDD[(Int, Array[String])] = {
    shuffledRDD.mapPartitions { iter =>
      // Start tracking Reducer Job CPU time
      val start = System.nanoTime()
      
      var n = 0
      // Grouping using fast Java StringBuilder to avoid GC spiral
      val groupedMap = scala.collection.mutable.HashMap[Int, java.lang.StringBuilder]()
      
      while (iter.hasNext) {
        val record = iter.next()
        n += 1
        // Implicitly use the integer Key as the "Word"
        if (record._1 != Int.MaxValue) {
          val key = record._1
          val docId = record._2(docIDColumnIndex)
          
          if (!groupedMap.contains(key)) groupedMap(key) = new java.lang.StringBuilder()
          else groupedMap(key).append(",")
          groupedMap(key).append(docId)
        }
      }
      
      val resultArr = new Array[(Int, Array[String])](n)
      var writeIdx = 0
      for ((key, sb) <- groupedMap) {
        resultArr(writeIdx) = (key, Array(key.toString, sb.toString))
        writeIdx += 1
      }
      groupedMap.clear()
      
      // Volume Pattern Protection
      // Pad exactly N - UniqueKeys dummies to preserve precise network volume 
      val dummyRecordTemplate = Array("DUMMY", "DUMMY")
      val paddingNeeded = n - writeIdx
      for (_ <- 0 until paddingNeeded) {
        resultArr(writeIdx) = (Int.MaxValue, dummyRecordTemplate)
        writeIdx += 1
      }
      
      // End tracking Reducer Job CPU time
      metrics.reducerJobTimeAcc.add(System.nanoTime() - start)
      resultArr.iterator
    }
  }

  // ===============================================================================================
  // Job: PageRank (One Iteration step) (Non-Oblivious Map Join)
  // WeaveShuffle to build Graph -> Iterative Broadcast of Ranks.
  // ===============================================================================================
  def runPageRankIteration(
      localGraphRDD: RDD[(Int, Array[String])], 
      broadcastRanks: Broadcast[scala.collection.mutable.HashMap[Int, Double]],
      metrics: WeaveMetrics,
      isFirstIter: Boolean
  )(implicit sc: SparkContext): Array[(Array[Double], Array[String])] = {

    localGraphRDD.mapPartitions { iter =>
      // Start tracking Reducer Job CPU time
      val start = System.nanoTime()
      
      // Retrieve the broadcasted PageRank values from the Driver.
      // This map contains (NodeID -> Current Iteration Rank / OutDegree).
      val ranksMap = broadcastRanks.value
      
      // Streaming read to avoid .toArray which will easily cause OOM
      // ArrayBuilder.make[Double] prevents massive JVM primitive boxing (Double -> java.lang.Double Object),
      // dramatically reducing memory fragmentation and GC pauses in TEE.
      val cList = scala.collection.mutable.ArrayBuilder.make[Double]()
      val tList = scala.collection.mutable.ArrayBuilder.make[String]()
      
      while(iter.hasNext) {
        val record = iter.next()
        if (record._1 != Int.MaxValue) { // Real
          cList += (ranksMap.getOrElse(record._1, 0.0))
          if (isFirstIter) tList += (record._2(1))
        } else { // Dummy filler for Volume Pattern Protection
          cList += (0.0)
          if (isFirstIter) tList += ("DUMMY")
        }
      }
      
      // Directly extract the primitive array
      val contribs = cList.result()
      // Only allocate and network-transfer the heavy String array in Iteration 1
      val targetStrs = if (isFirstIter) tList.result() else Array.empty[String]
      
      cList.clear(); tList.clear()
      
      // End tracking Reducer Job CPU time
      metrics.reducerJobTimeAcc.add(System.nanoTime() - start)
      Iterator((contribs, targetStrs))
    }.collect()
  }

  // ===============================================================================================
  // Job: PageRank Full (Driver Management)
  // ===============================================================================================
  def runPageRankFull(
      shuffledRDD: RDD[(Int, Array[String])], 
      metrics: WeaveMetrics, 
      numIter: Int, 
      numFields: Int, 
      numReducers: Int
  )(implicit sc: SparkContext): (RDD[(Int, Array[String])], Array[(Int, Array[String])]) = {
    
    // === [PAGE RANK LOGIC 0] ===
    // We extract the source & target from RDD[(Int, (Int, Array[String]))] for each Reducer
    // We use standard Java ArrayBuilder. Because OALLOC ensures EVERY partition has exactly `n_r` records,
    // the ArrayBuilder in every TEE will execute the EXACT same number of insertions and trigger the EXACT same capacity expansions.
    var compactGraph = shuffledRDD.mapPartitions { iter =>
        // Start tracking Reducer Job CPU time
        val start = System.nanoTime()
    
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
        
        // End tracking Reducer Job CPU time
        metrics.reducerJobTimeAcc.add(System.nanoTime() - start)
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
              val tempTargets = new Array[Array[Int]](len)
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

