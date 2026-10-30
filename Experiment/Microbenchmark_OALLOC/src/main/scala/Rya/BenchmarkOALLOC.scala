package Rya

import java.io.{File, FileWriter}
import scala.io.Source

// [Metrics class to track fine-grained performance of Allocation phases]
class AllocationMetrics {
  // Shared
  var nextFitTime: Long = 0L
  
  // OALLOC specific
  var osortByKeyTime: Long = 0L
  var revCompactTime: Long = 0L   // ReverseORCOMPACT_Record (Alg. 5 L24)
  
  // EnigMap specific
  var enigMapInitTime: Long = 0L
  var enigMapSearchTotalTime: Long = 0L
  var enigMapSearchCount: Long = 0L
  var osortByReducerIdTime: Long = 0L
}

object BenchmarkOALLOC {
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

  def formatTime(seconds: Double): String = {
    val mins = (seconds / 60).toInt
    val secs = seconds % 60
    if (mins > 0) f"$mins m $secs%.3f s" else f"$secs%.3f s"
  }
  
  // Index of the measured run whose TOTAL time is the median.
  def medianIndex(totals: Array[Double]): Int = {
    val n = totals.length
    if (n == 0) 0
    else totals.zipWithIndex.sortBy(_._1).apply((n - 1) / 2)._2
  }
  
  // ======================================================================================================
  // [Next Fit Strategy Calculation for EnigMap Method ONLY]
  def computeNextFitEnigMap(
      globalHistogram: Array[Int],
      numReducers: Int,
      nr_global: Int
  ): (Int, Array[Int], Array[Int]) = {
    // ======================================================================================================
    // Same alpha feasibility guard the Rya arm uses (OALLOC.requireAlphaFits), so
    // both arms agree on what a valid configuration is and neither one silently
    // re-derives its own n_r.
    OALLOC.requireAlphaFits(globalHistogram, numReducers, nr_global)

    val adjustedNrGlobal = nr_global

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
    
    // ======================================================================================================
    // 1. NextFit strategy
    val tNextFitStart = System.nanoTime()
    val (nr_global_final, cGlobal, assignmentArray) = computeNextFitEnigMap(globalHistogram, numReducers, nr_global)
    if (metrics != null) metrics.nextFitTime += (System.nanoTime() - tNextFitStart)
    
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
    
    val tInitStart = System.nanoTime()
    enigMap.initialize()
    if (metrics != null) metrics.enigMapInitTime += (System.nanoTime() - tInitStart)
    
    // Release the massive init array
    allAssignments = null
    
    // ======================================================================================================
    // 3. Tag real records FIRST with exact nw size
    var taggedMeta = new Array[Long](nw)
    
    // (ReducerID << 32) | (isDummy << 31) | (OriginalKey)
    // Ensures that OSORT prioritizes sorting by ReducerID, and secondly, places "Real" entries before "Dummy" ones!
    val tSearchStart = System.nanoTime()
    for (i <- 0 until nw) {
      val key = inKeys(i)
      val tag = enigMap.tree.SearchOrUpdate(key, -1, isUpdate = false)
      taggedMeta(i) = (tag.toLong << 32) | (0L << 31) | (key.toLong & 0x7FFFFFFFL)
    }
    if (metrics != null) {
      metrics.enigMapSearchTotalTime += (System.nanoTime() - tSearchStart)
      metrics.enigMapSearchCount += nw
    }
    
    // ======================================================================================================
    // 4. Count exact dummies via Coin Flip THEN Allocate exact memory >>>
    val D_Arr = new Array[Int](numReducers)
    for (j <- 0 until numReducers) {
       D_Arr(j) = math.max(0, nr_global_final - cGlobal(j))
    }
   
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
    }
    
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
    val tOsortStart = System.nanoTime()
    OSORT_Record.runOSORT(distMeta, distRecords)
    if (metrics != null) metrics.osortByReducerIdTime += (System.nanoTime() - tOsortStart)
    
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
    
    finalPartitions
  }
  // ======================================================================================================



  // ======================================================================================================
  // Main Execution
  // ======================================================================================================
  def main(args: Array[String]): Unit = {
    
    // ====================================================================================
    // [STAGE 1] Initialization & File Setup
    // Initialize output directories, clear previous logs, and set up CSV headers 
    // to store the benchmark results for both EnigMap and OALLOC methods.
    // ====================================================================================
    val resultDir = new java.io.File("result_plot")
    if (!resultDir.exists()) {
      resultDir.mkdirs()
      println(Console.GREEN + "[Init] Created directory: result_plot/" + Console.RESET)
    }
    
    val logFile = new java.io.File("result_plot/benchmark_OALLOC_log.txt")
    new java.io.PrintWriter(logFile).close()
    
    val enigCsvFile = new java.io.File("result_plot/benchmark_EnigMap.csv")
    val enigPw = new java.io.PrintWriter(enigCsvFile)
    // BITONIC_VERSION: the bitonic sort both arms use (empty for bucket / bucket_strict).
    enigPw.println("Mode,FileName,Repetition,Total,1.Best-Fit,2.EnigMap-Init,3.EnigMap-SearchTotal,4.OSORT-by-ReducerID,5.EnigMap-Rest,BITONIC_VERSION")
    enigPw.close()
    
    val oallocCsvFile = new java.io.File("result_plot/benchmark_OALLOC.csv")
    val oallocPw = new java.io.PrintWriter(oallocCsvFile)
    // 2.OSORT-by-Key sorts the n_w reals, 3.RevCompact places them into the r * quota slots (Alg. 5 L15, L24).
    oallocPw.println("Mode,FileName,Repetition,Total,1.Next-Fit,2.OSORT-by-Key,3.RevCompact,4.OALLOC-Rest,BITONIC_VERSION,OALLOC_SECURITY,LAMBDA")
    oallocPw.close()
  
    // ====================================================================================
    // [STAGE 2] Configuration Parsing
    // Parse environment variables and system properties to configure the benchmark suite 
    // (e.g., input directories, target files, algorithmic parameters).
    // ====================================================================================
    val inputDirStr = sys.props.getOrElse("INPUT_DIR", sys.env.getOrElse("INPUT_DIR", "../../../Python_Generate_Data/data_benchmark"))
    val dir = new File(inputDirStr)
    if (!dir.exists()) {
      println(Console.RED + s"[Error] Directory or file '$inputDirStr' not found." + Console.RESET)
      return
    }

    val enigmapFilesStr = sys.props.getOrElse("ENIGMAP_FILES", "")
    val oallocFilesStr = sys.props.getOrElse("OALLOC_FILES", "")
    val enigmapFiles = if (enigmapFilesStr.trim.isEmpty) Array.empty[File] else enigmapFilesStr.split(",").map(f => new File(dir, f.trim))
    val oallocFiles = if (oallocFilesStr.trim.isEmpty) Array.empty[File] else oallocFilesStr.split(",").map(f => new File(dir, f.trim))
    
    val algosEnigStr = sys.props.getOrElse("ALGOS_ENIGMAP", sys.env.getOrElse("ALGOS_ENIGMAP", "bitonic,bucket"))
    val algosOallocStr = sys.props.getOrElse("ALGOS_OALLOC", sys.env.getOrElse("ALGOS_OALLOC", "bucket_strict"))
    val algosEnigmap = if (algosEnigStr.trim.isEmpty) Array.empty[String] else algosEnigStr.split(",").map(_.trim.toLowerCase)
    val algosOalloc = if (algosOallocStr.trim.isEmpty) Array.empty[String] else algosOallocStr.split(",").map(_.trim.toLowerCase)

    val ocompactAlgo = sys.props.getOrElse("OCOMPACT_ALGO", sys.env.getOrElse("OCOMPACT_ALGO", "orcompact"))
    sys.props.put("OCOMPACT_ALGO", ocompactAlgo)
    
    val numReducers = sys.props.getOrElse("NUM_REDUCERS", "3").toInt
    val numWeavers = sys.props.getOrElse("NUM_WEAVERS", "3").toInt
    val alpha = sys.props.getOrElse("ALPHA", "1.5").toDouble
    val pageSize = sys.props.getOrElse("PAGE_SIZES", "8192").toInt
    val keyColumnName = sys.props.getOrElse("KEY_COLUMN_NAME", sys.env.getOrElse("KEY_COLUMN_NAME", "column0"))
    val repetitions = sys.props.getOrElse("REPETITIONS", sys.env.getOrElse("REPETITIONS", "3")).toInt

    // ===============================================================================================
    // WARM-UP REPETITION
    // The FIRST repetition of every experiment is a warm-up.
    // With REPETITIONS=1, the single run counts as a
    // measured run and the median degenerates to that run.
    // ===============================================================================================
    val warmupReps = if (repetitions >= 2) 1 else 0
    val measuredReps = repetitions - warmupReps
    if (warmupReps > 0)
      println(Console.YELLOW + s">>> Repetition 1 of $repetitions is a WARM-UP: it is printed and saved " +
              s"as '1(warmup)' but excluded from the median, which is taken over the remaining $measuredReps run(s)." + Console.RESET)
    val checkCorrectness = sys.props.getOrElse("CHECK_CORRECTNESS", sys.env.getOrElse("CHECK_CORRECTNESS", "true")).toBoolean
    // BITONIC_VERSION applies to both arms (OSORT_Record); OALLOC_SECURITY and LAMBDA to the OALLOC arm.
    OALLOC.requireValidOptions()
    val bitonicVersion = if (RecursiveBitonicSort.enabled) "recursive" else "padded"
    def bitonicFor(algo: String): String = if (algo == "bitonic") bitonicVersion else ""

    println("====================================================================")
    println("      Starting RYA OALLOC Benchmark Experiment            ")
    println("====================================================================")
    println(s"      BITONIC_VERSION = $bitonicVersion (both arms) | OALLOC_SECURITY = ${OALLOC.security}" +
            (if (OALLOC.lambdaOn) s" (LAMBDA = ${OALLOC.lambdaLabel})" else "") + " (OALLOC arm)")

    // ====================================================================================
    // [STAGE 3] JIT Compiler Warmup
    // Execute a minimal warmup phase to trigger the JVM's Just-In-Time (JIT) compiler. 
    // This pre-compiles hot paths and prevents cold-start latency or OutOfMemory errors 
    // during the actual large-scale experiments.
    // ====================================================================================
    println(Console.YELLOW + "=== Starting JIT Compiler Warmup ===" + Console.RESET)
    val warmupSize = 16384
    val warmupDataInts = Array.fill(warmupSize)(scala.util.Random.nextInt(512))
    val warmupKeys = warmupDataInts.distinct.sorted
    val warmupLocalHist = warmupKeys.map(k => warmupDataInts.count(_ == k))
    val warmupGlobalHist = warmupKeys.map(k => warmupDataInts.count(_ == k) * numWeavers)
    val warmupKeysArr = warmupDataInts
    val warmupRecordsArr = warmupDataInts.map(k => Array(k.toString, "dummy"))
    
    for (_ <- 1 to 2) {
      sys.props.put("OSORT_ALGO", "bitonic")
      val metrics = new AllocationMetrics()
      OALLOC.runOALLOC(warmupKeysArr, warmupRecordsArr, warmupLocalHist, warmupGlobalHist, numReducers, numWeavers, alpha, 2, metrics)
    }
    forceGcAndCooldown()
    println(Console.YELLOW + "=== JIT Warmup Complete ===\n" + Console.RESET)


    // ====================================================================================
    // [STAGE 4] BLOCK A: EnigMap Experiments
    // Process the massive EnigMap baseline routing algorithm across all specified files.
    // ====================================================================================
    // Skip file I/O if no algorithms are specified
    if (algosEnigmap.isEmpty) {
      println(Console.YELLOW + "\n====================================================================")
      println("[INFO] Skipping EnigMap Experiments (ALGOS_ENIGMAP is empty).")
      println("====================================================================\n" + Console.RESET)
    }
    else if (enigmapFiles.isEmpty) {
      println(Console.RED + "\n====================================================================")
      println("[WARNING] ALGOS_ENIGMAP is specified, but ENIGMAP_FILES is empty!")
      println("          Check your bash script filtering logic (e.g., '2^20Keys' condition).")
      println("====================================================================\n" + Console.RESET)
    } 
    else {
      for (file <- enigmapFiles) {
        val fileName = file.getName
        println(s"\n>>>> PROCESSING ENIGMAP FILE: $fileName")
        println("--------------------------------------------------------------------")
        
        var (keyArray, globalKeys, numUniqueKeys, originalHeader) = DataLoader.loadCsvData(file.getAbsolutePath, keyColumnName)
        if (keyArray.nonEmpty) {
          
          // [STAGE 4.1] Data Preparation & Ground Truth Histogram Calculation
          val totalRecords = keyArray.length
          var inKeys = new Array[Int](totalRecords)
          var inRecords = new Array[Array[String]](totalRecords)
          val lineIterator = Source.fromFile(file.getAbsolutePath).getLines().drop(1)
          var idx = 0
          
          // Streaming read to prevent Array[String] memory leak
          // Replacing `.toArray` with a while-loop streaming strategy. 
          while (lineIterator.hasNext && idx < totalRecords) {
            inRecords(idx) = DataLoader.splitCsv(lineIterator.next())
            inKeys(idx) = keyArray(idx)
            idx += 1
          }
          
          // Free memory
          keyArray = null
          globalKeys = null

          val numFields = originalHeader.length
          println(s"     [Info] Total Records: $totalRecords | Unique Keys: $numUniqueKeys")

          // By defining the array size as maxKey + 1, the index naturally acts as the canonical key.
          var maxKey = 0
          for (i <- 0 until totalRecords) {
              if (inKeys(i) > maxKey) maxKey = inKeys(i)
          }
          var localHistogramArr = new Array[Int](maxKey + 1)
          for (i <- 0 until totalRecords) {
              localHistogramArr(inKeys(i)) += 1
          }
          var globalHistogramArr = new Array[Int](maxKey + 1)
          for (i <- 0 to maxKey) {
              globalHistogramArr(i) = localHistogramArr(i) * numWeavers
          }
          
          // Force GC
          System.gc()
          
          // [STAGE 4.2] Algorithm Iteration (e.g., bitonic, bucket_strict)
          for (algoEnig <- algosEnigmap) {
            sys.props.put("OSORT_ALGO", algoEnig)
            println("\n       -------------------------------------------------------------")
            println(s"       Running [EnigMap] with [Algo: ${algoEnig.toUpperCase}] ($repetitions repetitions)... ")

            val enigTotalTimes = new Array[Double](repetitions)
            val enigNextFitTimes = new Array[Double](repetitions)
            val enigInitTimes = new Array[Double](repetitions)
            val enigSearchTimes = new Array[Double](repetitions)
            val enigOsortTimes = new Array[Double](repetitions)
            val enigRestTimes = new Array[Double](repetitions)
           
            // [STAGE 4.3] Repetition Loop for Stable Benchmarking
            for (r <- 0 until repetitions) {
              val metrics = new AllocationMetrics()
             
              val startEnig = System.currentTimeMillis()
              var pEnigMap = runBaselineEnigMap(inKeys, inRecords, globalHistogramArr, numReducers, numWeavers, alpha, numFields, pageSize, metrics)
              val endEnig = System.currentTimeMillis()

              // [STAGE 4.4] Integrity Check (Only on the first run to save time)
              if (r == 0 && checkCorrectness) {
                  print(Console.CYAN + s"         [Correctness Check] Verifying EnigMap (Atomicity & Conservation)...\n" + Console.RESET)
                  OALLOC.checkCorrectness(pEnigMap, inKeys)
              }
            
              enigTotalTimes(r) = (endEnig - startEnig) / 1000.0
              enigNextFitTimes(r) = metrics.nextFitTime / 1e9
              enigInitTimes(r) = metrics.enigMapInitTime / 1e9
              enigSearchTimes(r) = metrics.enigMapSearchTotalTime / 1e9
              enigOsortTimes(r) = metrics.osortByReducerIdTime / 1e9
              
              val sumDetailed = enigNextFitTimes(r) + enigInitTimes(r) + enigSearchTimes(r) + enigOsortTimes(r)
              enigRestTimes(r) = enigTotalTimes(r) - sumDetailed

              println(s"       -> Run (${r+1}/$repetitions)${if (r < warmupReps) " [WARM-UP]" else ""}... [Total: ${formatTime(enigTotalTimes(r))}]")
              println(s"          (1.Next-Fit: ${formatTime(enigNextFitTimes(r))} | 2.Init: ${formatTime(enigInitTimes(r))} | 3.Search: ${formatTime(enigSearchTimes(r))} | 4.OSORT: ${formatTime(enigOsortTimes(r))} | 5.Rest: ${formatTime(enigRestTimes(r))})")

              // Append THIS repetition to the CSV (warm-up included, tagged "N(warmup)").
              val repStr = if (r < warmupReps) s"${r + 1}(warmup)" else (r + 1).toString
              val fwRep = new FileWriter(enigCsvFile, true)
              fwRep.write(s"$algoEnig,$fileName,$repStr,${enigTotalTimes(r)},${enigNextFitTimes(r)},${enigInitTimes(r)},${enigSearchTimes(r)},${enigOsortTimes(r)},${enigRestTimes(r)},${bitonicFor(algoEnig)}\n")
              fwRep.close()
              
              // release memory
              pEnigMap = null
              forceGcAndCooldown()
            }


		    // ===============================================================================================
            // Summary & Logging Section
            // ===============================================================================================
            // [STAGE 4.5] Metric Aggregation and CSV Export
            // Aggregate over the MEASURED runs only (warm-up dropped).
            val m_enigTotalTimes = enigTotalTimes.drop(warmupReps)
            val m_enigNextFitTimes = enigNextFitTimes.drop(warmupReps)
            val m_enigInitTimes = enigInitTimes.drop(warmupReps)
            val m_enigSearchTimes = enigSearchTimes.drop(warmupReps)
            val m_enigOsortTimes = enigOsortTimes.drop(warmupReps)
            val m_enigRestTimes = enigRestTimes.drop(warmupReps)
            // Every metric below comes from the SAME run: the one whose total
            // time is the median of the measured runs.
            val medianIdx = medianIndex(m_enigTotalTimes)
            val medEnigTotalTimes = m_enigTotalTimes(medianIdx)
            val medEnigNextFitTimes = m_enigNextFitTimes(medianIdx)
            val medEnigInitTimes = m_enigInitTimes(medianIdx)
            val medEnigSearchTimes = m_enigSearchTimes(medianIdx)
            val medEnigOsortTimes = m_enigOsortTimes(medianIdx)
            val medEnigRestTimes = m_enigRestTimes(medianIdx)

            println(s"       [EnigMap Median run of $measuredReps measured]: Total: ${formatTime(medEnigTotalTimes)}")
          
            val fw = new FileWriter(logFile, true)
            fw.write("\n=====================================================================\n")
            fw.write(s"SortAlgo: $algoEnig, BITONIC_VERSION: ${bitonicFor(algoEnig)}, Mode: EnigMap, Input: $fileName ($repetitions runs: $warmupReps warm-up + $measuredReps measured)\n")
            fw.write(s"Median-Run Total    :  ${formatTime(medEnigTotalTimes)}\n")
            fw.write(s"  - 1.Next-Fit      :  ${formatTime(medEnigNextFitTimes)}\n")
            fw.write(s"  - 2.EnigMap-Init  :  ${formatTime(medEnigInitTimes)}\n")
            fw.write(s"  - 3.SearchTotal   :  ${formatTime(medEnigSearchTimes)}\n")
            fw.write(s"  - 4.OSORT RedID   :  ${formatTime(medEnigOsortTimes)}\n")
            fw.write(s"  - 5.EnigMap-Rest  :  ${formatTime(medEnigRestTimes)}\n")
            fw.close()
            
            val fwCsv = new FileWriter(enigCsvFile, true)
            fwCsv.write(s"$algoEnig,$fileName,Median,$medEnigTotalTimes,$medEnigNextFitTimes,$medEnigInitTimes,$medEnigSearchTimes,$medEnigOsortTimes,$medEnigRestTimes,${bitonicFor(algoEnig)}\n")
            fwCsv.close()
          }
          
          // Clean up heap memory before moving to the next file
          inKeys = null; inRecords = null; localHistogramArr = null; globalHistogramArr = null
          forceGcAndCooldown()
        }
      }
    }

    // ====================================================================================
    // [STAGE 5] BLOCK B: OALLOC Experiments
    // Process the optimized Oblivious Balanced Allocation routing algorithm.
    // ====================================================================================
    // Skip file I/O if no algorithms are specified
    if (algosOalloc.isEmpty) {
      println(Console.YELLOW + "\n====================================================================")
      println("[INFO] Skipping OALLOC Experiments (ALGOS_OALLOC is empty).")
      println("====================================================================\n" + Console.RESET)
    } 
    else if (oallocFiles.isEmpty) {
      println(Console.RED + "\n====================================================================")
      println("[WARNING] ALGOS_OALLOC is specified, but OALLOC_FILES is empty!")
      println("          Check your bash script filtering logic.")
      println("====================================================================\n" + Console.RESET)
    } 
    else {
      for (file <- oallocFiles) {
        val fileName = file.getName
        println(s"\n>>>> PROCESSING OALLOC FILE: $fileName")
        println("--------------------------------------------------------------------")
        
        var (keyArray, globalKeys, numUniqueKeys, originalHeader) = DataLoader.loadCsvData(file.getAbsolutePath, keyColumnName)
        if (keyArray.nonEmpty) {
          
          // [STAGE 5.1] Data Preparation & Ground Truth Histogram Calculation
          val totalRecords = keyArray.length
          var inKeys = new Array[Int](totalRecords)
          var inRecords = new Array[Array[String]](totalRecords)
          val lineIterator = Source.fromFile(file.getAbsolutePath).getLines().drop(1)
          var idx = 0
          
          // Streaming read to prevent Array[String] memory leak
          // Replacing `.toArray` with a while-loop streaming strategy. 
          while (lineIterator.hasNext && idx < totalRecords) {
            inRecords(idx) = DataLoader.splitCsv(lineIterator.next())
            inKeys(idx) = keyArray(idx)
            idx += 1
          }
          
          // Free Memory
          keyArray = null
          globalKeys = null

          val numFields = originalHeader.length
          println(s"     [Info] Total Records: $totalRecords | Unique Keys: $numUniqueKeys")
          
          var maxKey = 0
          for (i <- 0 until totalRecords) {
              if (inKeys(i) > maxKey) maxKey = inKeys(i)
          }
          var localHistogramArr = new Array[Int](maxKey + 1)
          for (i <- 0 until totalRecords) {
              localHistogramArr(inKeys(i)) += 1
          }
          var globalHistogramArr = new Array[Int](maxKey + 1)
          for (i <- 0 to maxKey) {
              globalHistogramArr(i) = localHistogramArr(i) * numWeavers
          }
          
          // Free Memory
          System.gc()
        
          // [STAGE 5.2] Algorithm Iteration (e.g., bitonic, bucket_strict)
          for (algoOalloc <- algosOalloc) {
            sys.props.put("OSORT_ALGO", algoOalloc)
            
            println("\n       -------------------------------------------------------------")
            println(s"       Running [OALLOC] with [Algo: ${algoOalloc.toUpperCase}] ($repetitions repetitions)...")
            
            val oallocTotalTimes = new Array[Double](repetitions)
            val oaNextFitTimes = new Array[Double](repetitions)
            val oaOsortKeyTimes = new Array[Double](repetitions)
            val oaRevCompactTimes = new Array[Double](repetitions)
            val oallocTags = s"${bitonicFor(algoOalloc)},${OALLOC.security},${OALLOC.lambdaLabel}"
            val oaRestTimes = new Array[Double](repetitions)
                      
            // [STAGE 5.3] Repetition Loop for Stable Benchmarking
            for (r <- 0 until repetitions) {
              val metrics = new AllocationMetrics()

              val startOalloc = System.currentTimeMillis()
              var (realCounts, pOalloc) = OALLOC.runOALLOC(inKeys, inRecords, localHistogramArr, globalHistogramArr, numReducers, numWeavers, alpha, numFields, metrics)
              val endOalloc = System.currentTimeMillis()
            
              // [STAGE 5.4] Integrity Check (Only on the first run to save time)
              if (r == 0 && checkCorrectness) {
                  print(Console.CYAN + s"         [Correctness Check] Verifying OALLOC (Atomicity & Conservation)...\n" + Console.RESET)
                  OALLOC.checkCorrectness(pOalloc, inKeys)
                  OALLOC.checkQuotas(pOalloc, globalHistogramArr, numReducers, numWeavers, alpha)
              }

              oallocTotalTimes(r) = (endOalloc - startOalloc) / 1000.0
              oaNextFitTimes(r) = metrics.nextFitTime / 1e9
              oaOsortKeyTimes(r) = metrics.osortByKeyTime / 1e9
              oaRevCompactTimes(r) = metrics.revCompactTime / 1e9

              val sumDetailed = oaNextFitTimes(r) + oaOsortKeyTimes(r) + oaRevCompactTimes(r)
              oaRestTimes(r) = oallocTotalTimes(r) - sumDetailed

              println(s"       -> Run (${r+1}/$repetitions)${if (r < warmupReps) " [WARM-UP]" else ""}... [Total: ${formatTime(oallocTotalTimes(r))}]")
              println(s"          (1.NextFit: ${formatTime(oaNextFitTimes(r))} | 2.OSORT-Key: ${formatTime(oaOsortKeyTimes(r))} | 3.RevCompact: ${formatTime(oaRevCompactTimes(r))} | 4.Rest: ${formatTime(oaRestTimes(r))})")

              // Append THIS repetition to the CSV (warm-up included, tagged "N(warmup)").
              val repStr = if (r < warmupReps) s"${r + 1}(warmup)" else (r + 1).toString
              val fwRep = new FileWriter(oallocCsvFile, true)
              fwRep.write(s"$algoOalloc,$fileName,$repStr,${oallocTotalTimes(r)},${oaNextFitTimes(r)},${oaOsortKeyTimes(r)},${oaRevCompactTimes(r)},${oaRestTimes(r)},$oallocTags\n")
              fwRep.close()
              
              // release memory
              pOalloc = null
              forceGcAndCooldown()
            }

		    // ===============================================================================================
            // Summary & Logging Section
            // ===============================================================================================
            // [STAGE 5.5] Metric Aggregation and CSV Export
            // Aggregate over the MEASURED runs only (warm-up dropped).
            val m_oallocTotalTimes = oallocTotalTimes.drop(warmupReps)
            val m_oaNextFitTimes = oaNextFitTimes.drop(warmupReps)
            val m_oaOsortKeyTimes = oaOsortKeyTimes.drop(warmupReps)
            val m_oaRevCompactTimes = oaRevCompactTimes.drop(warmupReps)
            val m_oaRestTimes = oaRestTimes.drop(warmupReps)
            // Every metric below comes from the SAME run: the one whose total
            // time is the median of the measured runs.
            val medianIdx = medianIndex(m_oallocTotalTimes)
            val medOallocTotalTimes = m_oallocTotalTimes(medianIdx)
            val medOaNextFitTimes = m_oaNextFitTimes(medianIdx)
            val medOaOsortKeyTimes = m_oaOsortKeyTimes(medianIdx)
            val medOaRevCompactTimes = m_oaRevCompactTimes(medianIdx)
            val medOaRestTimes = m_oaRestTimes(medianIdx)

            println(s"       [OALLOC Median run of $measuredReps measured]: Total: ${formatTime(medOallocTotalTimes)}")
            
            val fwRya = new FileWriter(logFile, true)
            fwRya.write("\n=====================================================================\n")
            fwRya.write(s"SortAlgo: $algoOalloc, BITONIC_VERSION: ${bitonicFor(algoOalloc)}, OALLOC_SECURITY: ${OALLOC.security}" +
                        (if (OALLOC.lambdaOn) s" (LAMBDA = ${OALLOC.lambdaLabel})" else "") +
                        s", Mode: OALLOC, Input: $fileName ($repetitions runs: $warmupReps warm-up + $measuredReps measured)\n")
            fwRya.write(s"Median-Run Total     : ${formatTime(medOallocTotalTimes)}\n")
            fwRya.write(s"  - 1.Next-Fit       : ${formatTime(medOaNextFitTimes)}\n")
            fwRya.write(s"  - 2.OSORT-Key      : ${formatTime(medOaOsortKeyTimes)}\n")
            fwRya.write(s"  - 3.RevCompact     : ${formatTime(medOaRevCompactTimes)}\n")
            fwRya.write(s"  - 4.OALLOC-Rest    : ${formatTime(medOaRestTimes)}\n")
            fwRya.close()
            
            val fwCsv = new FileWriter(oallocCsvFile, true)
            fwCsv.write(s"$algoOalloc,$fileName,Median,$medOallocTotalTimes,$medOaNextFitTimes,$medOaOsortKeyTimes,$medOaRevCompactTimes,$medOaRestTimes,$oallocTags\n")
            fwCsv.close()
          } 
          
          // Free memeory
          inKeys = null; inRecords = null; localHistogramArr = null; globalHistogramArr = null
          forceGcAndCooldown()
        }
      }
    }
    
    println("\n====================================================================")
    println("All experiments completed! Log saved to: result_plot/benchmark_OALLOC_log.txt")
    println("Raw result saved to: result_plot/benchmark_OALLOC.csv & result_plot/benchmark_EnigMap.csv")
    println("====================================================================")
  }
}
