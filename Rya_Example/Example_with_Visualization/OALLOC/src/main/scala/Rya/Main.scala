package Rya

import scala.io.Source
import java.io.File

// [Metrics class to track fine-grained performance of Allocation phases]
class AllocationMetrics {
  // Shared
  var nextFitTime: Long = 0L
  
  // OALLOC specific
  var osortByKeyTime: Long = 0L
  
  // EnigMap specific
  var enigMapInitTime: Long = 0L
  var enigMapSearchTotalTime: Long = 0L
  var enigMapSearchCount: Long = 0L
  var osortByReducerIdTime: Long = 0L
}

object Main {
  // Explicit GC enforcer to reset memory state between heavy experiments
  def forceGcAndCooldown(waitTimeMs: Long = 100): Unit = {
    val runtime = Runtime.getRuntime
    val usedMemoryBefore = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024)
    System.gc()
    System.runFinalization()
    Thread.sleep(waitTimeMs)
    val usedMemoryAfter = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024)
    println(s"      [JVM] GC Cooldown: ${usedMemoryBefore}MB -> ${usedMemoryAfter}MB.")
  }

  // ======================================================================================================
  // [Next Fit Strategy Calculation for EnigMap Method ONLY]
  def computeNextFitEnigMap(
      globalHistogram: Array[Int],
      numReducers: Int,
      nr_global: Int
  ): (Int, Array[Int], Array[Int]) = {
    // ======================================================================================================
    // For better usage, check whether the current alhpa works, and adjast the current alpha to be larger
    // Should be removed for strict oblivious environment!!!
    var adjustedNrGlobal = nr_global
    val maxFreq = globalHistogram.max
    if (adjustedNrGlobal < maxFreq) {
        adjustedNrGlobal = maxFreq
    }
    
    // Local look-ahead simulation function to check if elements spill past available reducers
    def checkFit(capacity: Int): Boolean = {
        var binsUsed = 0
        var currentBinLoad = 0
        for (i <- 0 until globalHistogram.length) {
            val freq = globalHistogram(i)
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
        val n_global = globalHistogram.sum
        val adjustedAlpha = (adjustedNrGlobal.toDouble * numReducers) / n_global
        println(Console.RED + f"      [WARNING] Alpha is too small! nr_global auto-adjusted from $nr_global to $adjustedNrGlobal. Adjusted Alpha = $adjustedAlpha%.2f" + Console.RESET)
    }
    
    // ======================================================================================================
    // Start Next-Fit
    val C_global = Array.fill(numReducers)(0)
    val k_len = globalHistogram.length
    val assignmentArray = new Array[Int](k_len)

    var currentReducer = 0
    var currentLoad = 0

    // Forward Linear Scan (O(k) strictly oblivious)
    for (i <- 0 until k_len) {
        val freq = globalHistogram(i)
        
        // Weave Algorithm 1 condition: while kv_real[j] + h[k] <= kv_tot
        // If adding this freq exceeds kv_tot, we MUST move to the next reducer.
        // We use (freq > 0) to ensure dummy keys (freq=0) don't trigger unnecessary reducer jumps
        // even if the currentLoad has already exceeded kv_tot due to a previous massive key.
        val exceeds = if (currentLoad + freq > adjustedNrGlobal && freq > 0) 1 else 0
        
        // Obliviously jump to next reducer and reset its load
        currentReducer = OALLOC.cMove(exceeds, currentReducer, currentReducer + 1)
        currentLoad = OALLOC.cMove(exceeds, currentLoad, 0)
        
        // Safety Cap: if alpha is too small, dump remaining items to the last reducer
        // to prevent OutOfBounds Exceptions when writing to C_global
        val cappedReducer = OALLOC.cMove(
            if (currentReducer >= numReducers) 1 else 0, 
            currentReducer, 
            numReducers - 1
        )
        
        assignmentArray(i) = cappedReducer
        currentLoad += freq
        
        // Obliviously update C_global array without data-dependent indexing
        for (j <- 0 until numReducers) {
            val diffJ = j ^ cappedReducer
            val isTarget = 1 - ((diffJ | -diffJ) >>> 31).toInt
            C_global(j) += isTarget * freq
        }
    }
    
    // <<< VISUALIZATION: Restored Next-Fit Visualization (Adapted for LastKey) >>>
    println("      ┌── [VISUALIZATION: Next-Fit Assignment] ─────────────────")
    for (i <- 0 until math.min(15, k_len)) {
        val freq = globalHistogram(i)
        val r = assignmentArray(i)
        println(s"      │ Key: $i -> Reducer: $r (Global Freq: $freq)")
    }
    if (k_len > 15) println("      │ ... (truncated)")
    println("      └────────────────────────────────────────────────────────────────")
    
    (adjustedNrGlobal, C_global, assignmentArray)
  }
  // ======================================================================================================

  // ======================================================================================================
  // [Baseline (EnigMap Method)]
  // Flow (Tag -> Pad -> OSORT -> Distribute)
  def runBaselineEnigMap(
      inKeys: Array[Int],
      inRecords: Array[Array[String]],
      globalHistogram: Array[Int],
      numReducers: Int,
      numWeavers: Int,
      alpha: Double,
      numFields: Int,
      pageSize: Int,
      metrics: AllocationMetrics = null
  ): Array[(Array[Int], Array[Boolean], Array[Array[String]])] = {

    val nw = inKeys.length
    val n_global = globalHistogram.sum
    val nr_global = math.ceil(alpha * n_global / numReducers).toInt
    
    println("      ┌── [CONFIGURATION] ─────────────────────────────────────────────")
    println(s"      │ localRecords n_w: $nw | numReducers: $numReducers | numWeavers: $numWeavers | Alpha: $alpha")
    println(s"      │ globalRecords: n = $n_global")
    println(s"      │ Each reducer will receive in total n_r = ($alpha * $n_global / $numReducers) = $nr_global records from $numWeavers Weavers.")
    println("      └────────────────────────────────────────────────────────────────")
    
    // ======================================================================================================
    // 1. NextFit strategy
    println(Console.BLUE + "\n[Baseline EnigMap Phase 1] Executing Next-Fit Assignment..." + Console.RESET)
    val tNextFitStart = System.nanoTime()
    val (nr_global_final, cGlobal, assignmentArray) = computeNextFitEnigMap(globalHistogram, numReducers, nr_global)
    println(s"      nr_global_final = $nr_global_final")
    if (metrics != null) metrics.nextFitTime += (System.nanoTime() - tNextFitStart)
    
    println(Console.BLUE + "\n[Baseline EnigMap Phase 2] Initializing EnigMap with ALL assignments..." + Console.RESET)
    // Converts the Canonical Array into the format required by EnigMap
    val k_len = globalHistogram.length
    var allAssignments = new Array[(Int, Int)](k_len)
    for (i <- 0 until k_len) {
        allAssignments(i) = (i, assignmentArray(i))
    }
    
    // ======================================================================================================
    // 2. Initialize EnigMap with maxCapacity equal to the number of unique keys
    val maxCapacity = allAssignments.length
    var enigMap = new EnigMap(allAssignments, Z = 4, maxCapacity, pageSize)
    
    println(Console.CYAN + s"      [Baseline EnigMap] Loading ${allAssignments.length} unique keys into EnigMap..." + Console.RESET)
    val tInitStart = System.nanoTime()
    enigMap.initialize()
    if (metrics != null) metrics.enigMapInitTime += (System.nanoTime() - tInitStart)
    
    // <<< VISUALIZATION: Restored EnigMap Tree Visualization >>>
    println("\n================================================")
    println("EnigMap Tree:")
    enigMap.tree.RecursivePrint()
    println("================================================")
    
    // Release the massive init array
    allAssignments = null
    
    // ======================================================================================================
    // 3. Tag real records FIRST with exact nw size
    println(Console.BLUE + "\n[Baseline EnigMap Phase 3] Tagging Real Records via EnigMap..." + Console.RESET)
    var taggedMeta = new Array[Long](nw)
    
    // <<< VISUALIZATION: Restored Tagging Visualization >>>
    println("      ┌── [VISUALIZATION: Tagging Real Records] ───────────────────────")
    val tSearchStart = System.nanoTime()
    for (i <- 0 until nw) {
      val key = inKeys(i)
      val tag = enigMap.tree.SearchOrUpdate(key, -1, isUpdate = false)
      taggedMeta(i) = (tag.toLong << 32) | (0L << 31) | (key.toLong & 0x7FFFFFFFL)
      
      if (i < 10) println(s"      │ Record[Key: $key] tagged with Reducer Tag -> $tag")
      else if (i == 10) println("      │ ... (truncated for brevity)")
    }
    if (metrics != null) {
      metrics.enigMapSearchTotalTime += (System.nanoTime() - tSearchStart)
      metrics.enigMapSearchCount += nw
    }
    println("      └────────────────────────────────────────────────────────────────")
    
    // ======================================================================================================
    // 4. Count exact dummies via Coin Flip THEN Allocate exact memory >>>
    println(Console.BLUE + "\n[Baseline EnigMap Phase 4] Counting Dummies & Exact Memory Allocation..." + Console.RESET)
    val D_Arr = new Array[Int](numReducers)
    for (j <- 0 until numReducers) {
       D_Arr(j) = math.max(0, nr_global_final - cGlobal(j))
    }
   
    // <<< VISUALIZATION: Restored Dummy Counting Visualization >>>
    println("      ┌── [VISUALIZATION: Dummy Padding via Branchless Coin (1/w)] ───────")
    val w_prob = 1.0 / numWeavers.toDouble
    val gen_dummies = new Array[Int](numReducers)

    for (i <- 0 until numReducers) {
      val d_val = D_Arr(i)
      var dummiesAddedLocally = 0
      for (_ <- 0 until d_val) {
        val coinResult = if (scala.util.Random.nextDouble() < w_prob) 1 else 0
        dummiesAddedLocally += coinResult
      }
      gen_dummies(i) = dummiesAddedLocally
      println(s"      │ Reducer $i: Global Dummies Needed = $d_val | Added Locally (Coin Flip) = $dummiesAddedLocally")
    }
    println("      └────────────────────────────────────────────────────────────────")
    
    // Allocate exact memory
    val totalItems = nw + gen_dummies.sum
    var distMeta = new Array[Long](totalItems) 
    var distRecords = new Array[Array[String]](totalItems)
    
    // Copy real records
    System.arraycopy(taggedMeta, 0, distMeta, 0, nw)
    System.arraycopy(inRecords, 0, distRecords, 0, nw)
    taggedMeta = null
    
    // Pad Dummies to the exact memory
    val sharedDummy = Array.fill(numFields)("")
    var writeIdx = nw
    for (i <- 0 until numReducers) {
      val dummiesToPad = gen_dummies(i)
      for (_ <- 0 until dummiesToPad) {
        // The key for the dummy: 0x7FFFFFFF.
        distMeta(writeIdx) = (i.toLong << 32) | (1L << 31) | 0x7FFFFFFFL 
        distRecords(writeIdx) = sharedDummy
        writeIdx += 1
      }
    }
    
    // Free Memory
    enigMap.free()
    enigMap = null

    // ======================================================================================================
    // 5. OSORT based on ReducerID and distribute
    println(Console.BLUE + "\n[Baseline EnigMap Phase 5] Routing Dummies & Records directly via OSORT..." + Console.RESET)
    
    // <<< VISUALIZATION: Restored Before/After OSORT Visualization (Adapted for SoA) >>>
    println("      ┌── [VISUALIZATION: Final Distribution via OSORT] ───────────────")
    println("      │ --- BEFORE OSORT ---")
    for (i <- 0 until math.min(10, totalItems)) {
        val isDummy = ((distMeta(i) >>> 31) & 1L) == 1L
        val rType = if (isDummy) "DUMMY" else "REAL "
        val tagRaw = (distMeta(i) >>> 32).toInt
        println(s"      │ Index $i: [$rType] Tag -> $tagRaw")
    }
    if (totalItems > 10) println("      │ ... (truncated)")
    println("      └────────────────────────────────────────────────────────────────" + Console.RESET)
    
    val tOsortStart = System.nanoTime()
    OSORT_Record.runOSORT(distMeta, distRecords)
    if (metrics != null) metrics.osortByReducerIdTime += (System.nanoTime() - tOsortStart)
    
    println("      │ --- AFTER OSORT (Sorted by ReducerID) ---")
    for (i <- 0 until math.min(10, totalItems)) {
        val isDummy = ((distMeta(i) >>> 31) & 1L) == 1L
        val rType = if (isDummy) "DUMMY" else "REAL "
        val tag = (distMeta(i) >>> 32).toInt
        println(s"      │ Index $i: [$rType] Tag -> $tag")
    }
    if (totalItems > 10) println("      │ ... (truncated)")
    println("      └────────────────────────────────────────────────────────────────" + Console.RESET)
    
    // ======================================================================================================
    // 6. Distribute to Reducers (Oblivious Partitioning)
    // STEP 1: Branchless counting to determine exact array sizes
    val counts = new Array[Int](numReducers)
    for (i <- 0 until totalItems) {
        val tag = (distMeta(i) >>> 32).toInt
        
        // diff | -diff guarantees the sign bit is 1 if diff != 0, and 0 if diff == 0.
        val diff = tag ^ Int.MaxValue
        val isValid = ((diff | -diff) >>> 31).toInt
        val safeTag = OALLOC.cMove(isValid, 0, tag)
        
        for (r <- 0 until numReducers) {
            // Strictly branchless bitwise logic
            val diffR = r ^ safeTag
            val rMatch = 1 - ((diffR | -diffR) >>> 31).toInt
            counts(r) += (isValid & rMatch)
        }
    }

    val finalPartitions = new Array[(Array[Int], Array[Boolean], Array[Array[String]])](numReducers)
    var currentOffset = 0

    // STEP 2: Strict Sequential allocation
    for (r <- 0 until numReducers) {
        val size = counts(r)
        
        val pKeys = new Array[Int](size)
        val pIsDummies = new Array[Boolean](size)
        val pRecords = new Array[Array[String]](size)

        // Since OSORT perfectly clustered the elements and boundary sizes are public (computed obliviously),
        // we extract the partitions using deterministic block copy. Zero instruction branch leakage.
        // Unpack from Meta during partition extraction
        for (i <- 0 until size) {
            val srcIdx = currentOffset + i
            val meta = distMeta(srcIdx)
            
            pKeys(i) = (meta & 0x7FFFFFFFL).toInt // Key is in the lowest 31 bits here!
            pIsDummies(i) = ((meta >>> 31) & 1L) == 1L
            pRecords(i) = distRecords(srcIdx)
        }
        
        finalPartitions(r) = (pKeys, pIsDummies, pRecords)
        currentOffset += size
    }

    // Free Memory
    distMeta = null
    distRecords = null
    
    // <<< VISUALIZATION: Restored Final Partition Visualization >>>
    println("      │ --- Final Partition ---")
    for (tag <- 0 until numReducers) {
       val partSize = finalPartitions(tag)._1.length
       println(s"      │ Reducer $tag Partition constructed with exactly $partSize items.")
    }
    println("      └────────────────────────────────────────────────────────────────")
    
    finalPartitions
  }
  // ======================================================================================================

  def main(args: Array[String]): Unit = {
    // 1. Load Configurations from build.sbt javaOptions
    val inputFile = sys.props.getOrElse("INPUT_FILE", "Weaver_0.csv")
    val histFile = sys.props.getOrElse("HIST_FILE", "Weaver_0_hist.csv")
    val numReducers = sys.props.getOrElse("NUM_REDUCERS", "3").toInt
    val numWeavers = sys.props.getOrElse("NUM_WEAVERS", "3").toInt
    val alpha = sys.props.getOrElse("ALPHA", "1.2").toDouble
    val keyCol = sys.props.getOrElse("KEY_COLUMN_NAME", "column0")
    
    // Configuration fetch for Sort and Shuffle Algorithms
    val sortAlgo = sys.props.getOrElse("OSORT_ALGO", "bitonic")
    val shuffleAlgo = sys.props.getOrElse("SHUFFLE_ALGO", "orshuffle")
    val ocompactAlgo = sys.props.getOrElse("OCOMPACT_ALGO", "orcompact")

    // Configuration for PageSize of EnigMap
    val pageSize = sys.props.getOrElse("PAGE_SIZES", "8192").toInt
    
    // CheckCorrectness?
    val CheckCorrectness = sys.props.getOrElse("CHECK_CORRECTNESS", "true").toBoolean
    // Skip EnigMap Method for this test?
    val skipEnigMap = sys.props.getOrElse("SKIP_ENIGMAP", "false").toBoolean

    println("\n=========================================================================")
    println("Oblivious Balanced Allocation")
    println("=========================================================================")
    
    // Print the active configurations to console
    println(Console.YELLOW + f"[Config] NUM_WEAVERS   : $numWeavers")
    println(f"[Config] NUM_REDUCERS  : $numReducers")
    println(f"[Config] ALPHA         : $alpha")
    println(f"[Config] OSORT_ALGO     : $sortAlgo")
    println(f"[Config] SHUFFLE_ALGO  : $shuffleAlgo")
    println(f"[Config] OCOMPACT_ALGO : $ocompactAlgo")
    println(f"[Config] SKIP_ENIGMAP  : $skipEnigMap" + Console.RESET)
    // OALLOC_SECURITY / LAMBDA (OALLOC only; the EnigMap baseline keeps its coin-flip padding)
    OALLOC.requireValidOptions()
    println(Console.YELLOW + f"[Config] OALLOC_SECURITY : ${OALLOC.security}" +
            (if (OALLOC.lambdaOn) s" (LAMBDA = ${OALLOC.lambdaLabel}: C(lambda) pairs from every weaver to every reducer)"
             else " (coin-flip padding)") + Console.RESET)

    // 2. Load Data using
    println(s"\n[Step 0] Loading Weaver records from $inputFile...")
    var (keyArray, globalKeys, _, originalHeader) = DataLoader.loadCsvData(inputFile, keyCol)
    // Derive numFields securely from the header
    val numFields = originalHeader.length
    
    // SoA for records
    val nw = keyArray.length
    var inKeys = new Array[Int](nw)
    var inRecords = new Array[Array[String]](nw)
    
    var idx = 0
    val linesIter = Source.fromFile(inputFile).getLines().drop(1)
    while (linesIter.hasNext) {
      val line = linesIter.next()
      val parts = DataLoader.splitCsv(line)
      inKeys(idx) = keyArray(idx)
      inRecords(idx) = parts
      idx += 1
    }
    keyArray = null
    globalKeys = null

    // Compute LocalHist, it could be obtained from OHIST directly
    println(s"[Step 0.5] Computing Local Histogram from Weaver records, it could be obtained from OHIST directly...")
    println(s"[Step 0.6] Also Simulating Global Histogram (Local Histogram * NumWeavers)...")
    val localCounts = scala.collection.mutable.Map[Int, Int]().withDefaultValue(0)
    
    for (i <- 0 until nw) {
        localCounts(inKeys(i)) += 1
    }
    
    // OHIST returns canonical arrays, meaning keys with count 0 are ALSO present.
    val canonicalKeys = localCounts.keys.toSeq.sorted.toArray
    val k_len = if (canonicalKeys.isEmpty) 0 else canonicalKeys.max + 1

    val localHistogramArr = new Array[Int](k_len)
    val globalHistogramArr = new Array[Int](k_len)

    for (k <- canonicalKeys) {
        localHistogramArr(k) = localCounts(k)
        // Simulate Global Histogram by multiplying local counts by numWeavers
        // In actual deployment, this is replaced by the real OHIST protocol.
        globalHistogramArr(k) = localCounts(k) * numWeavers
    }

    // =========================================================================
    // Run OALLOC
    // OALLOC ignores pageSize
    // =========================================================================
    println(Console.MAGENTA + "\n=========================================================================")
    println(s"RUNNING OALLOC | Input: $inputFile")
    println("=========================================================================" + Console.RESET)
    
    // [Initialize OAlloc metrics object and calculate total & rest times]
    val oallocMetrics = new AllocationMetrics()
    val startOAlloc = System.nanoTime()
    var (realCounts, pOAlloc) = OALLOC.runOALLOC(inKeys, inRecords, localHistogramArr, globalHistogramArr, numReducers, numWeavers, alpha, numFields, oallocMetrics)
    val timeOAlloc = System.nanoTime() - startOAlloc
    
    // =========================================================================
    // Optional Correctness Check
    if (CheckCorrectness) {
      OALLOC.checkCorrectness(pOAlloc, inKeys)
      OALLOC.checkQuotas(pOAlloc, globalHistogramArr, numReducers, numWeavers, alpha)
    }
    
    // Save OALLOC Result
    DataLoader.saveToReducerInputs(pOAlloc, originalHeader)
    
    // =========================================================================
    // [OALLOC Detailed Performance Report]
    val sumDetailedOAlloc = oallocMetrics.nextFitTime + oallocMetrics.osortByKeyTime
    val restOAllocTime = timeOAlloc - sumDetailedOAlloc

    println("\n==========================================================")
    println("   Detailed Performance Metrics (OALLOC)            ")
    println("==========================================================")
    println(f"  - 1. Next-Fit              : ${oallocMetrics.nextFitTime / 1e9}%.4f s")
    println(f"  - 2. OSORT by Key          : ${oallocMetrics.osortByKeyTime / 1e9}%.4f s")
    println(f"  - 3. OALLOC-Rest           : ${restOAllocTime / 1e9}%.4f s")
    println("----------------------------------------------------------")
    println(Console.GREEN + f"  => 4. OALLOC-Total         : ${timeOAlloc / 1e9}%.4f s" + Console.RESET)
    println("==========================================================")

    pOAlloc = null
    forceGcAndCooldown()

    if (!skipEnigMap) {
    
      // =========================================================================
      // Run Baseline: EnigMap
      // =========================================================================
      println(Console.MAGENTA + "\n\n\n=========================================================================")
      println(s"RUNNING Baseline (EnigMap) | Input: $inputFile | PageSize: $pageSize")
      println(s"Warning: EnigMap Method (Especially Initialization & Search) requires much more time than OALLOC!")
      println("=========================================================================" + Console.RESET)
      
      // [Initialize EnigMap metrics object and calculate detailed times]
      val enigMetrics = new AllocationMetrics()
      val startEnigMap = System.nanoTime()
      var pEnigMap = runBaselineEnigMap(inKeys, inRecords, globalHistogramArr, numReducers, numWeavers, alpha, numFields, pageSize, enigMetrics)
      val timeEnigMap = System.nanoTime() - startEnigMap
      
      // =========================================================================
      // Optional Correctness Check
      if (CheckCorrectness) {
        OALLOC.checkCorrectness(pEnigMap, inKeys)
      }
      
      // Save EnigMap Result
      DataLoader.saveToReducerInputs(pEnigMap, originalHeader)
      
      // =========================================================================
      // [EnigMap Detailed Performance Report]
      val sumDetailedEnig = enigMetrics.nextFitTime + enigMetrics.enigMapInitTime + 
                            enigMetrics.enigMapSearchTotalTime + enigMetrics.osortByReducerIdTime
      val restEnigMapTime = timeEnigMap - sumDetailedEnig
      
      // Calculate Average Search Time in milliseconds for readability
      val avgSearchMs = if (enigMetrics.enigMapSearchCount > 0) 
                          (enigMetrics.enigMapSearchTotalTime / 1e6) / enigMetrics.enigMapSearchCount 
                        else 0.0

      println("\n==========================================================")
      println("   Detailed Performance Metrics (Baseline EnigMap)  ")
      println("==========================================================")
      println(f"  - 1. Next-Fit              : ${enigMetrics.nextFitTime / 1e9}%.4f s")
      println(f"  - 2. EnigMap-Init          : ${enigMetrics.enigMapInitTime / 1e9}%.4f s")
      println(f"  - 3. EnigMap-SearchTotal   : ${enigMetrics.enigMapSearchTotalTime / 1e9}%.4f s")
      println(f"  - 4. OSORT by ReducerID    : ${enigMetrics.osortByReducerIdTime / 1e9}%.4f s")
      println(f"  - 5. EnigMap-Rest          : ${restEnigMapTime / 1e9}%.4f s")
      println("----------------------------------------------------------")
      println(Console.GREEN + f"  => 6. EnigMap-Total        : ${timeEnigMap / 1e9}%.4f s" + Console.RESET)
      println(Console.YELLOW + f"  => 7. EnigMap-SearchAvg    : $avgSearchMs%.4f ms/op" + Console.RESET)
      println("==========================================================")
      
      pEnigMap = null
      forceGcAndCooldown()
    }
  }
}
