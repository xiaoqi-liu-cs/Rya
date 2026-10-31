package Rya

import java.io.{File, FileWriter}
import scala.io.Source

// [TIME TRACKING ADDED: RyaMetrics class to pass around and accumulate nanosecond timings]
class RyaMetrics {
  // Baseline
  var baselineOsort1Time: Long = 0L
  var baselineScanTime: Long = 0L
  var baseOalignCompactTime: Long = 0L
  var baseOalignRevCompactTime: Long = 0L
  var baseOalignRestTime: Long = 0L
  
  // OHIST
  var olabelOsortTime: Long = 0L
  var olabelRestTime: Long = 0L
  var obinsumTime: Long = 0L
  var oalignOsortTime: Long = 0L
  var oalignRevCompactTime: Long = 0L
  var oalignRestTime: Long = 0L
}

object BenchmarkOHIST {

  // ====================================================================================
  // Helper Functions
  // ====================================================================================
  def forceGcAndCooldown(waitTimeMs: Long = 100): Unit = {
    val runtime = Runtime.getRuntime
    val usedMemoryBefore = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024 * 1024)
    System.gc()
    System.runFinalization()
    Thread.sleep(waitTimeMs)
    val usedMemoryAfter = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024 * 1024)
    println(s"          [JVM] GC: ${usedMemoryBefore}GB -> ${usedMemoryAfter}GB.")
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

  // Parse BATCH_SIZE
  def parseBatchSize(batchConf: String, numUniqueKeys: Int): Int = {
    if (batchConf.toLowerCase == "numuniquekeys") {
      numUniqueKeys
    } else if (batchConf.toLowerCase.startsWith("numuniquekeys/")) {
      val divisor = batchConf.substring("numuniquekeys/".length).toInt
      math.max(2, numUniqueKeys / divisor)
    } else {
      batchConf.toInt
    }
  }

  def limitInputRecords(input: Array[Int], maxRecords: Int): Array[Int] = {
    if (maxRecords > 0 && maxRecords < input.length) input.take(maxRecords) else input
  }

  // ====================================================================================
  // Baseline Implementation
  // ====================================================================================
  // [TIME TRACKING ADDED: metrics parameter]
  def runBaseline(inputData: Array[Int], globalKeys: Array[Int], metrics: RyaMetrics = null): Array[(Int, Int)] = {
    val n = inputData.length
    val numUniqueKeys = globalKeys.length
    
    // ====================================================================================
    // 1. Oblivious Sort on the entire input
    // [TIME TRACKING ADDED: OSORT measurement]
    val tOsortStart = System.nanoTime()
    var sortedInput = OSORT.runOSORT(inputData)
    if (metrics != null) metrics.baselineOsort1Time += (System.nanoTime() - tOsortStart)

    // ====================================================================================
    // 2. Linear scan to generate Counter array (size n)
    // [TIME TRACKING ADDED: Linear Scan measurement]
    val tScanStart = System.nanoTime()
    var counterKeys = new Array[Int](n)
    var counterCounts = new Array[Int](n)
    var tmpCount = 1

    for (i <- 0 until n) {
      // Check if it's the last element of a group or the last element of the array
      val isLastOfGroup = (i == n - 1) || (sortedInput(i) != sortedInput(i + 1))
      
      if (isLastOfGroup) {
        counterKeys(i) = sortedInput(i)
        counterCounts(i) = tmpCount
        tmpCount = 1
      } else {
        // -1 represents dummy
        counterKeys(i) = -1 
        counterCounts(i) = 0
        tmpCount += 1
      }
    }
    if (metrics != null) metrics.baselineScanTime += (System.nanoTime() - tScanStart)

    // Release big array for better JVM GC
    sortedInput = null

    // ====================================================================================
    // BASELINE 3. OALIGN
    val tOalignTotalStart = System.nanoTime()
    var tOalignCompactDuration = 0L
    var tOalignRevCompactDuration = 0L

    // ------------------------------------------------------------------------------------
    // OALIGN Step 1: Pack records for OCOMPACT
    var D_sort = new Array[Long](n)
    // Added metadata array M_compact for Forward Compact
    var M_compact = new Array[Int](n) 
    for (i <- 0 until n) {
      val k = counterKeys(i)
      val isReal = if (k != -1) -1 else 0
      val finalLoc = (k & isReal) | (Int.MaxValue & ~isReal)
      D_sort(i) = (finalLoc.toLong << 32) | (counterCounts(i) & 0xFFFFFFFFL)
      
      // Set mark to 1 for valid items, 0 for dummies (Branchless)
      M_compact(i) = isReal & 1 
    }

    counterKeys = null
    counterCounts = null

    // ------------------------------------------------------------------------------------
    // OALIGN Step 2: Forward Compact
    // Since the array is already ordered by the initial OSORT, 
    // we just need to compact valid items to the front.
    val tBaselineCompactStart = System.nanoTime()
    OCompact.run(D_sort, M_compact, n)
    tOalignCompactDuration = System.nanoTime() - tBaselineCompactStart
    if (metrics != null) metrics.baseOalignCompactTime += tOalignCompactDuration
    
    M_compact = null

    // ------------------------------------------------------------------------------------
    // OALIGN Step 3: ReverseOCompact on the front k items
    // Since Forward Compact packed all real elements to the front, we only extract the first 'numUniqueKeys' slots.
    var D_compact = new Array[Long](numUniqueKeys)
    for (i <- 0 until numUniqueKeys) {
      // Branchless repack, guard against edge case where numUniqueKeys > n
      val isWithinN = if (i < n) -1 else 0
      val safeIndex = i & isWithinN
      val pair = D_sort(safeIndex)
      
      val loc = (pair >>> 32).toInt
      val count = pair.toInt
      
      val isRealLoc = if (loc != Int.MaxValue) -1 else 0
      val isReal = isWithinN & isRealLoc
      
      // Reverse format: [32-bit count] | [32-bit loc]. Dummies must have count = -1
      val finalCount = (count & isReal) | (-1 & ~isReal)
      val finalLoc2 = (loc & isReal) | (0 & ~isReal)
      
      D_compact(i) = (finalCount.toLong << 32) | (finalLoc2 & 0xFFFFFFFFL)
    }
    D_sort = null

    val tRevCompactStart = System.nanoTime()
    ReverseOCompact.run(D_compact, numUniqueKeys)
    tOalignRevCompactDuration = System.nanoTime() - tRevCompactStart
    if (metrics != null) metrics.baseOalignRevCompactTime += tOalignRevCompactDuration

    // ------------------------------------------------------------------------------------
    // OALIGN Step 4: Extract Canonical Histogram
    val finalH = new Array[Int](numUniqueKeys)
    for (i <- 0 until numUniqueKeys) {
      val pair = D_compact(i)
      val count = (pair >>> 32).toInt
      val isRealCount = if (count != -1) -1 else 0
      finalH(i) = (count & isRealCount) | (0 & ~isRealCount)
    }
    D_compact = null

    if (metrics != null) {
      val tOalignTotalDuration = System.nanoTime() - tOalignTotalStart
      metrics.baseOalignRestTime += (tOalignTotalDuration - tOalignCompactDuration - tOalignRevCompactDuration)
    }
    
    globalKeys.zip(finalH)
  }

  // ====================================================================================
  // Main Execution
  // ====================================================================================
  def main(args: Array[String]): Unit = {
    val bitonicVersion = sys.props.getOrElse("BITONIC_VERSION", sys.env.getOrElse("BITONIC_VERSION", "default")).trim.toLowerCase
    require(Set("default", "padded", "recursive").contains(bitonicVersion),
      "BITONIC_VERSION must be default, padded, or recursive")
    if (bitonicVersion != "default") sys.props.put("BITONIC_VERSION", bitonicVersion)

    val resultDir = new java.io.File("result_plot")
    if (!resultDir.exists()) {
      resultDir.mkdirs() // equivalent to mkdir -p result_plot
      println(Console.GREEN + "[Init] Created directory: result_plot/" + Console.RESET)
    }
    
    // Clear log txt file
    val logFile = new java.io.File("result_plot/benchmark_OHIST_log.txt")
    new java.io.PrintWriter(logFile).close() // > result_plot/benchmark_OHIST_log.txt
    
    // Initialize Baseline CSV Header
    val baselineCsvFile = new java.io.File("result_plot/benchmark_Baseline.csv")
    val basePw = new java.io.PrintWriter(baselineCsvFile)
    basePw.println("Mode,FileName,Repetition,Total,1.OSORT,2.LinearScan,3-1.OALIGN-Compact,3-2.OALIGN-RevCompact,3-3.OALIGN-Rest")
    basePw.close()
    
    // Initialize OHIST CSV Header
    val ohistCsvFile = new java.io.File("result_plot/benchmark_OHIST.csv")
    val ohistPw = new java.io.PrintWriter(ohistCsvFile)
    ohistPw.println("Mode,BatchSize,FileName,Repetition,Total,1-1.OLABEL-OSORT,1-2.OLABEL-Rest,2.OBINSUM(OCNT),3-1.OALIGN-OSORT,3-2.OALIGN-RevCompact,3-3.OALIGN-Rest")
    ohistPw.close()

    val enigMapHistCsvFile = new java.io.File(s"result_plot/benchmark_EnigMap_HIST_${bitonicVersion}.csv")
    val enigMapHistPw = new java.io.PrintWriter(enigMapHistCsvFile)
    enigMapHistPw.println("Mode,FileName,Repetition,Total,InputPreparation,EnigMapConstruction,EnigMapInitialize,RecordUpdates,HistogramReadback,BitonicVersion")
    enigMapHistPw.close()
  
    val inputDirStr = sys.props.getOrElse("INPUT_DIR", sys.env.getOrElse("INPUT_DIR", "../../../Python_Generate_Data/data_benchmark"))
    val dir = new File(inputDirStr)
    if (!dir.exists()) {
      println(Console.RED + s"[Error] Directory or file '$inputDirStr' not found." + Console.RESET)
      return
    }

    // Read separated files from Sys Props and point to result_plot
    val baselineFilesStr = sys.props.getOrElse("BASELINE_FILES", "")
    val ohistFilesStr = sys.props.getOrElse("OHIST_FILES", "")
    val enigMapHistFilesStr = sys.props.getOrElse("ENIGMAP_HIST_FILES", "")
    
    // Map a comma-separated string passed from Bash into an array of File objects.
    val baselineFiles = if (baselineFilesStr.trim.isEmpty) Array.empty[File] else baselineFilesStr.split(",").map(f => new File(dir, f.trim))
    val ohistFiles = if (ohistFilesStr.trim.isEmpty) Array.empty[File] else ohistFilesStr.split(",").map(f => new File(dir, f.trim))
    val enigMapHistFiles = if (enigMapHistFilesStr.trim.isEmpty) Set.empty[String] else enigMapHistFilesStr.split(",").map(_.trim).toSet
    
    // Receive separate algos strings for Baseline and OHIST
    val algosBaseStr = sys.props.getOrElse("ALGOS_BASELINE", sys.env.getOrElse("ALGOS_BASELINE", "bitonic,bucket"))
    val algosOhistStr = sys.props.getOrElse("ALGOS_OHIST", sys.env.getOrElse("ALGOS_OHIST", "bucket_strict"))
    
    // For ReverseOCompact
    val ocompactAlgo = sys.props.getOrElse("OCOMPACT_ALGO", sys.env.getOrElse("OCOMPACT_ALGO", "orcompact"))
    sys.props.put("OCOMPACT_ALGO", ocompactAlgo)
    
    val batchSizesStr = sys.props.getOrElse("BATCH_SIZES", sys.env.getOrElse("BATCH_SIZES", "numUniqueKeys"))
    val keyColumnName = sys.props.getOrElse("KEY_COLUMN_NAME", sys.env.getOrElse("KEY_COLUMN_NAME", "column0"))
    val repetitions = sys.props.getOrElse("REPETITIONS", sys.env.getOrElse("REPETITIONS", "3")).toInt
    val enigMapHistPageSize = sys.props.getOrElse("ENIGMAP_HIST_PAGE_SIZE", sys.env.getOrElse("ENIGMAP_HIST_PAGE_SIZE", "8192")).toInt
    val benchmarkRecordLimit = sys.props.getOrElse("BENCHMARK_RECORD_LIMIT", sys.env.getOrElse("BENCHMARK_RECORD_LIMIT", "0")).toInt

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
    val enigMapHistCheckCorrectness = sys.props.getOrElse(
      "ENIGMAP_HIST_CHECK_CORRECTNESS",
      sys.env.getOrElse("ENIGMAP_HIST_CHECK_CORRECTNESS", checkCorrectness.toString)
    ).toBoolean

    // Safely split strings into arrays, handle empty strings correctly to allow skipping
    val algosBaseline = if (algosBaseStr.trim.isEmpty) Array.empty[String] else algosBaseStr.split(",").map(_.trim.toLowerCase)
    val algosOhist = if (algosOhistStr.trim.isEmpty) Array.empty[String] else algosOhistStr.split(",").map(_.trim.toLowerCase)
    val batchConfigurations = batchSizesStr.split(",").map(_.trim)
    
    println("====================================================================")
    println("      Starting RYA OHIST Benchmark Experiment            ")
    println("====================================================================")

    // ===================================================================
    // JIT Compiler Warmup Phase
    println(Console.YELLOW + "=== Starting JIT Compiler Warmup ===" + Console.RESET)
    val warmupSize = 262144
    var warmupData = Array.fill(warmupSize)(scala.util.Random.nextInt(256))
    val warmupKeys = warmupData.distinct.sorted
    for (_ <- 1 to 3) {
      sys.props.put("OSORT_ALGO", "bitonic") // Warmup with basic algo
      runBaseline(warmupData.clone(), warmupKeys)
      OHIST.runOHIST(warmupData.clone(), warmupKeys.length, warmupKeys)
    }
    warmupData = null
    forceGcAndCooldown()
    println(Console.YELLOW + "=== JIT Warmup Complete ===\n" + Console.RESET)
    // ===================================================================

    // =======================================================================================================
    // BLOCK A: Baseline Experiments
    // Iterates through Baseline algorithms (Using the independent baseline file array)
    // =======================================================================================================
    for (file <- baselineFiles) {
      val fileName = file.getName
      println(s"\n>>>> PROCESSING BASELINE FILE: $fileName")
      println("--------------------------------------------------------------------")
      
      var (inputDataInts, globalKeys, numUniqueKeys) = DataLoader.loadCsvData(file.getAbsolutePath, keyColumnName)
      if (inputDataInts.nonEmpty) {
        val sourceRecordCount = inputDataInts.length
        inputDataInts = limitInputRecords(inputDataInts, benchmarkRecordLimit)
        val totalRecords = inputDataInts.length
        println(s"     [Info] Total Records: $totalRecords${if (totalRecords != sourceRecordCount) s" (prefix of $sourceRecordCount)" else ""} | Unique Keys: $numUniqueKeys")

        // Plaintext Ground Truth Calculation (Non-Oblivious)
        // First, group the input elements and compute frequencies in a local map.
        var expectedCountsMap = inputDataInts.groupBy(identity).mapValues(_.length).toMap
        // Construct the ground truth array by mapping over globalKeys.
        // This guarantees that the array length is ALWAYS exactly numUniqueKeys.
        // If a key 'x' from globalKeys does not exist in the current input data,
        // expectedCountsMap.getOrElse(k, 0) will safely fall back to 0, producing (x, 0) at the exact position.
        var groundTruthArr = globalKeys.map(k => (k, expectedCountsMap.getOrElse(k, 0)))
        
        for (algoBase <- algosBaseline) {
          // IMPORTANT: Inject OSORT_ALGO into sys props so OSORT.scala picks it up!
          sys.props.put("OSORT_ALGO", algoBase)
          println("\n       -------------------------------------------------------------")
          println(s"       Running [Baseline] with [Algo: ${algoBase.toUpperCase}] ($repetitions repetitions)... ")

          // Check Correctness specifically for this Baseline algorithm
          if (checkCorrectness) {
            print(Console.CYAN + s"         [Correctness Check] Verifying $algoBase Baseline..." + Console.RESET)
            var testDataBaseline = inputDataInts.clone()
            val baseResArray = runBaseline(testDataBaseline, globalKeys)
            
            // The exact layout must match groundTruthArr to verify both Baseline Histogram & RevCompact routed counters correctly.
            val isBaseCorrect = groundTruthArr.sameElements(baseResArray)
            
            testDataBaseline = null
          
            if (isBaseCorrect) {
               println(Console.GREEN + " PASSED!" + Console.RESET)
            } else {
               println(Console.RED + " FAILED!" + Console.RESET)
               return 
            }
            forceGcAndCooldown()
          }

          // [TIME TRACKING ADDED: Arrays for detailed timing breakdown]
          val baselineTotalTimes = new Array[Double](repetitions)
          val baseOsort1Times = new Array[Double](repetitions)
          val baseScanTimes = new Array[Double](repetitions)
          val baseOalignCompactTimes = new Array[Double](repetitions)
          val baseOalignRevCompactTimes = new Array[Double](repetitions)
          val baseOalignRestTimes = new Array[Double](repetitions)
         
          for (r <- 0 until repetitions) {
            var baselineData = inputDataInts.clone()
            val metrics = new RyaMetrics()
           
            // Start Total Time Recording (Measured completely independently)
            val startBaseline = System.currentTimeMillis()
            runBaseline(baselineData, globalKeys, metrics)
            val endBaseline = System.currentTimeMillis()
          
            baselineTotalTimes(r) = (endBaseline - startBaseline) / 1000.0
            baseOsort1Times(r) = metrics.baselineOsort1Time / 1e9
            baseScanTimes(r) = metrics.baselineScanTime / 1e9
            baseOalignCompactTimes(r) = metrics.baseOalignCompactTime / 1e9
            baseOalignRevCompactTimes(r) = metrics.baseOalignRevCompactTime / 1e9
            baseOalignRestTimes(r) = metrics.baseOalignRestTime / 1e9

            println(s"       -> Run (${r+1}/$repetitions)${if (r < warmupReps) " [WARM-UP]" else ""}... [Total: ${formatTime(baselineTotalTimes(r))}]")
            println(s"          (1.OSORT: ${formatTime(baseOsort1Times(r))} | 2.LinearScan: ${formatTime(baseScanTimes(r))} | 3-1.OALIGN-Compact: ${formatTime(baseOalignCompactTimes(r))} | 3-2.OALIGN-RevCompact: ${formatTime(baseOalignRevCompactTimes(r))} | 3-3.OALIGN-Rest: ${formatTime(baseOalignRestTimes(r))})")

            // Append THIS repetition to the CSV (warm-up included, tagged "N(warmup)").
            val repStr = if (r < warmupReps) s"${r + 1}(warmup)" else (r + 1).toString
            val fwRep = new FileWriter(baselineCsvFile, true)
            fwRep.write(s"$algoBase,$fileName,$repStr,${baselineTotalTimes(r)},${baseOsort1Times(r)},${baseScanTimes(r)},${baseOalignCompactTimes(r)},${baseOalignRevCompactTimes(r)},${baseOalignRestTimes(r)}\n")
            fwRep.close()
          
            baselineData = null
            forceGcAndCooldown()
          }
		  
		  // ===============================================================================================
          // Summary & Logging Section
          // ===============================================================================================
          // Aggregate over the MEASURED runs only (warm-up dropped).
          val m_baselineTotalTimes = baselineTotalTimes.drop(warmupReps)
          val m_baseOsort1Times = baseOsort1Times.drop(warmupReps)
          val m_baseScanTimes = baseScanTimes.drop(warmupReps)
          val m_baseOalignCompactTimes = baseOalignCompactTimes.drop(warmupReps)
          val m_baseOalignRevCompactTimes = baseOalignRevCompactTimes.drop(warmupReps)
          val m_baseOalignRestTimes = baseOalignRestTimes.drop(warmupReps)
          // Every metric below comes from the SAME run: the one whose total
          // time is the median of the measured runs.
          val medianIdx = medianIndex(m_baselineTotalTimes)
          val medBaselineTotalTimes = m_baselineTotalTimes(medianIdx)
          val medBaseOsort1Times = m_baseOsort1Times(medianIdx)
          val medBaseScanTimes = m_baseScanTimes(medianIdx)
          val medBaseOalignCompactTimes = m_baseOalignCompactTimes(medianIdx)
          val medBaseOalignRevCompactTimes = m_baseOalignRevCompactTimes(medianIdx)
          val medBaseOalignRestTimes = m_baseOalignRestTimes(medianIdx)

          println(s"       [Baseline Median run of $measuredReps measured]: Total: ${formatTime(medBaselineTotalTimes)}")
          println(s"       (1.OSORT: ${formatTime(medBaseOsort1Times)} | 2.LinearScan: ${formatTime(medBaseScanTimes)} | 3-1.OALIGN-Compact: ${formatTime(medBaseOalignCompactTimes)} | 3-2.OALIGN-RevCompact: ${formatTime(medBaseOalignRevCompactTimes)} | 3-3.OALIGN-Rest: ${formatTime(medBaseOalignRestTimes)})")
        
          val fw = new FileWriter(logFile, true)
          fw.write("\n=====================================================================\n")
          fw.write(s"SortAlgo: $algoBase, Mode: Baseline, Input: $fileName ($repetitions runs: $warmupReps warm-up + $measuredReps measured)\n")
          fw.write(s"Median-Run Total    :  ${formatTime(medBaselineTotalTimes)}\n")
          fw.write(s"  - 1.OSORT         :  ${formatTime(medBaseOsort1Times)}\n")
          fw.write(s"  - 2.Linear Scan   :  ${formatTime(medBaseScanTimes)}\n")
          fw.write(s"  - 3-1.OALIGN Comp :  ${formatTime(medBaseOalignCompactTimes)}\n")
          fw.write(s"  - 3-2.OALIGN RevC :  ${formatTime(medBaseOalignRevCompactTimes)}\n")
          fw.write(s"  - 3-3.OALIGN Rest :  ${formatTime(medBaseOalignRestTimes)}\n")
          fw.close()
          
          // Append raw seconds to Baseline CSV
          val fwCsv = new FileWriter(baselineCsvFile, true)
          fwCsv.write(s"$algoBase,$fileName,Median,$medBaselineTotalTimes,$medBaseOsort1Times,$medBaseScanTimes,$medBaseOalignCompactTimes,$medBaseOalignRevCompactTimes,$medBaseOalignRestTimes\n")
          fwCsv.close()
        }
        
        // Memory cleanup moved completely out of the inner loop to prevent NullPointerException
        inputDataInts = null
        globalKeys = null
        expectedCountsMap = null
        groundTruthArr = null
        forceGcAndCooldown()
      }
    }
    // ---------------------------------------------------------------

    // =======================================================================================================
    // BLOCK B: OHIST Experiments
    // Iterates through OHIST algorithms (Using the independent OHIST file array)
    // =======================================================================================================
    for (file <- ohistFiles) {
      val fileName = file.getName
      println(s"\n>>>> PROCESSING OHIST FILE: $fileName")
      println("--------------------------------------------------------------------")
      
      var (inputDataInts, globalKeys, numUniqueKeys) = DataLoader.loadCsvData(file.getAbsolutePath, keyColumnName)
      if (inputDataInts.nonEmpty) {
        val sourceRecordCount = inputDataInts.length
        inputDataInts = limitInputRecords(inputDataInts, benchmarkRecordLimit)
        val totalRecords = inputDataInts.length
        println(s"     [Info] Total Records: $totalRecords${if (totalRecords != sourceRecordCount) s" (prefix of $sourceRecordCount)" else ""} | Unique Keys: $numUniqueKeys")
        
        // Plaintext Ground Truth Calculation (Non-Oblivious)
        // First, group the input elements and compute frequencies in a local map.
        var expectedCountsMap = inputDataInts.groupBy(identity).mapValues(_.length).toMap
        // Construct the ground truth array by mapping over globalKeys.
        // This guarantees that the array length is ALWAYS exactly numUniqueKeys.
        // If a key 'x' from globalKeys does not exist in the current input data,
        // expectedCountsMap.getOrElse(k, 0) will safely fall back to 0, producing (x, 0) at the exact position.
        var groundTruthArr = globalKeys.map(k => (k, expectedCountsMap.getOrElse(k, 0)))
      
        for (algoOhist <- algosOhist) {
          // IMPORTANT: Inject OSORT_ALGO into sys props so OSORT.scala picks it up!
          sys.props.put("OSORT_ALGO", algoOhist)
          
          for (batchConf <- batchConfigurations) {
            val batchSize = parseBatchSize(batchConf, numUniqueKeys)
            println("\n       -------------------------------------------------------------")
            println(s"       Running [OHIST] with [Algo: ${algoOhist.toUpperCase}], BATCH_SIZE=$batchSize ($repetitions repetitions)...")
            
            // Check Correctness specifically for this OHIST algorithm and batch configuration
            if (checkCorrectness) {
              print(Console.CYAN + s"         [Correctness Check] Verifying $algoOhist OHIST..." + Console.RESET)
              var testDataOHIST = inputDataInts.clone()
              val ohistResArray = OHIST.runOHIST(testDataOHIST, batchSize, globalKeys)
              
              // The exact layout must match groundTruthArr to verify both OHIST & RevCompact routed counters correctly.
              val isOHISTCorrect = groundTruthArr.sameElements(ohistResArray)
              
              testDataOHIST = null

              if (isOHISTCorrect) {
                 println(Console.GREEN + " PASSED!" + Console.RESET)
              } else {
                 println(Console.RED + " FAILED!" + Console.RESET)
                 return 
              }
              forceGcAndCooldown()
            }

            // [TIME TRACKING ADDED: Arrays for detailed timing breakdown]
            val ohistTotalTimes = new Array[Double](repetitions)
            val ohistOlabelOsortTimes = new Array[Double](repetitions)
            val ohistOlabelRestTimes = new Array[Double](repetitions)
            val ohistObinsumTimes = new Array[Double](repetitions)
            val ohistOalignOsortTimes = new Array[Double](repetitions)
            val ohistOalignRevCompactTimes = new Array[Double](repetitions)
            val ohistOalignRestTimes = new Array[Double](repetitions)
                      
            for (r <- 0 until repetitions) {
              var ohistData = inputDataInts.clone()
              val metrics = new RyaMetrics()

              val startOHIST = System.nanoTime()
              OHIST.runOHIST(ohistData, batchSize, globalKeys, metrics)
              val endOHIST = System.nanoTime()
            
              ohistTotalTimes(r) = (endOHIST - startOHIST) / 1e9
              ohistOlabelOsortTimes(r) = metrics.olabelOsortTime / 1e9
              ohistOlabelRestTimes(r) = metrics.olabelRestTime / 1e9
              ohistObinsumTimes(r) = metrics.obinsumTime / 1e9
              ohistOalignOsortTimes(r) = metrics.oalignOsortTime / 1e9
              ohistOalignRevCompactTimes(r) = metrics.oalignRevCompactTime / 1e9
              ohistOalignRestTimes(r) = metrics.oalignRestTime / 1e9

              // <<<< MODIFIED: Update println to display new metric names >>>>
              println(s"       -> Run (${r+1}/$repetitions)${if (r < warmupReps) " [WARM-UP]" else ""}... [Total: ${formatTime(ohistTotalTimes(r))}]")
              println(s"          (1-1.OLABEL-OSORT: ${formatTime(ohistOlabelOsortTimes(r))} | 1-2.OLABEL-Rest: ${formatTime(ohistOlabelRestTimes(r))} | 2.OBINSUM(OCNT): ${formatTime(ohistObinsumTimes(r))} | 3-1.OALIGN-OSORT: ${formatTime(ohistOalignOsortTimes(r))} | 3-2.OALIGN-RevCompact: ${formatTime(ohistOalignRevCompactTimes(r))} | 3-3.OALIGN-Rest: ${formatTime(ohistOalignRestTimes(r))})")

              // Append THIS repetition to the CSV (warm-up included, tagged "N(warmup)").
              val repStr = if (r < warmupReps) s"${r + 1}(warmup)" else (r + 1).toString
              val fwRep = new FileWriter(ohistCsvFile, true)
              fwRep.write(s"$algoOhist,$batchConf,$fileName,$repStr,${ohistTotalTimes(r)},${ohistOlabelOsortTimes(r)},${ohistOlabelRestTimes(r)},${ohistObinsumTimes(r)},${ohistOalignOsortTimes(r)},${ohistOalignRevCompactTimes(r)},${ohistOalignRestTimes(r)}\n")
              fwRep.close()
              
              ohistData = null
              forceGcAndCooldown()
            }

		    // ===============================================================================================
            // Summary & Logging Section
            // ===============================================================================================
            // Aggregate over the MEASURED runs only (warm-up dropped).
            val m_ohistTotalTimes = ohistTotalTimes.drop(warmupReps)
            val m_ohistOlabelOsortTimes = ohistOlabelOsortTimes.drop(warmupReps)
            val m_ohistOlabelRestTimes = ohistOlabelRestTimes.drop(warmupReps)
            val m_ohistObinsumTimes = ohistObinsumTimes.drop(warmupReps)
            val m_ohistOalignOsortTimes = ohistOalignOsortTimes.drop(warmupReps)
            val m_ohistOalignRevCompactTimes = ohistOalignRevCompactTimes.drop(warmupReps)
            val m_ohistOalignRestTimes = ohistOalignRestTimes.drop(warmupReps)
            // Every metric below comes from the SAME run: the one whose total
            // time is the median of the measured runs.
            val medianIdx = medianIndex(m_ohistTotalTimes)
            val medOhistTotalTimes = m_ohistTotalTimes(medianIdx)
            val medOhistOlabelOsortTimes = m_ohistOlabelOsortTimes(medianIdx)
            val medOhistOlabelRestTimes = m_ohistOlabelRestTimes(medianIdx)
            val medOhistObinsumTimes = m_ohistObinsumTimes(medianIdx)
            val medOhistOalignOsortTimes = m_ohistOalignOsortTimes(medianIdx)
            val medOhistOalignRevCompactTimes = m_ohistOalignRevCompactTimes(medianIdx)
            val medOhistOalignRestTimes = m_ohistOalignRestTimes(medianIdx)

            println(s"       [OHIST Median run of $measuredReps measured]: Total: ${formatTime(medOhistTotalTimes)}")
            println(s"       (1-1.OLABEL-OSORT: ${formatTime(medOhistOlabelOsortTimes)} | 1-2.OLABEL-Rest: ${formatTime(medOhistOlabelRestTimes)} | 2.OBINSUM(OCNT): ${formatTime(medOhistObinsumTimes)} | 3-1.OALIGN-OSORT: ${formatTime(medOhistOalignOsortTimes)} | 3-2.OALIGN-RevCompact: ${formatTime(medOhistOalignRevCompactTimes)} | 3-3.OALIGN-Rest: ${formatTime(medOhistOalignRestTimes)})")
            
            val fwRya = new FileWriter(logFile, true)
            fwRya.write("\n=====================================================================\n")
            fwRya.write(s"SortAlgo: $algoOhist, Mode: OHIST, Input: $fileName, BATCH_SIZE: $batchConf ($batchSize) ($repetitions runs: $warmupReps warm-up + $measuredReps measured)\n")
            fwRya.write(s"Median-Run Total     : ${formatTime(medOhistTotalTimes)}\n")
            fwRya.write(s"  - 1-1.OLABEL OSORT : ${formatTime(medOhistOlabelOsortTimes)}\n")
            fwRya.write(s"  - 1-2.OLABEL Rest  : ${formatTime(medOhistOlabelRestTimes)}\n")
            fwRya.write(s"  - 2.OBINSUM(OCNT)  : ${formatTime(medOhistObinsumTimes)}\n")
            fwRya.write(s"  - 3-1.OALIGN OSORT : ${formatTime(medOhistOalignOsortTimes)}\n")
            fwRya.write(s"  - 3-2.OALIGN RevC  : ${formatTime(medOhistOalignRevCompactTimes)}\n")
            fwRya.write(s"  - 3-3.OALIGN Rest  : ${formatTime(medOhistOalignRestTimes)}\n")
            fwRya.close()
            
            val fwCsv = new FileWriter(ohistCsvFile, true)
            // Expected: Mode,BatchSize,FileName,Total,1-1.OLABEL-OSORT,1-2.OLABEL-Rest,2.OBINSUM(OCNT),3-1.OALIGN-OSORT,3-2.OALIGN-RevCompact,3-3.OALIGN-Rest
            fwCsv.write(s"$algoOhist,$batchConf,$fileName,Median,$medOhistTotalTimes,$medOhistOlabelOsortTimes,$medOhistOlabelRestTimes,$medOhistObinsumTimes,$medOhistOalignOsortTimes,$medOhistOalignRevCompactTimes,$medOhistOalignRestTimes\n")
            fwCsv.close()
            // ---------------------------------------------------
          }
        } 
        
        if (enigMapHistFiles.contains(fileName)) {
          println(s"\n       Running [EnigMap Histogram, bitonic=$bitonicVersion] with pageSize=$enigMapHistPageSize ($repetitions repetitions)...")
          val enigMapHistTotalTimes = new Array[Double](repetitions)
          val enigMapHistPrepTimes = new Array[Double](repetitions)
          val enigMapHistConstructionTimes = new Array[Double](repetitions)
          val enigMapHistInitTimes = new Array[Double](repetitions)
          val enigMapHistUpdateTimes = new Array[Double](repetitions)
          val enigMapHistReadbackTimes = new Array[Double](repetitions)

          for (r <- 0 until repetitions) {
            val metrics = new EnigMapHistogramMetrics()
            val startEnigMapHist = System.nanoTime()
            val enigMapHistogram = EnigMapHistogram.run(inputDataInts, globalKeys, enigMapHistPageSize, metrics)
            enigMapHistTotalTimes(r) = (System.nanoTime() - startEnigMapHist) / 1e9
            enigMapHistPrepTimes(r) = metrics.inputPreparationNs / 1e9
            enigMapHistConstructionTimes(r) = metrics.mapConstructionNs / 1e9
            enigMapHistInitTimes(r) = metrics.initializationNs / 1e9
            enigMapHistUpdateTimes(r) = metrics.updateNs / 1e9
            enigMapHistReadbackTimes(r) = metrics.readbackNs / 1e9

            if (enigMapHistCheckCorrectness) {
              require(groundTruthArr.sameElements(enigMapHistogram), s"EnigMap histogram correctness failed for $fileName")
              println(Console.GREEN + s"         [Correctness Check] EnigMap histogram passed for $totalRecords records." + Console.RESET)
            }

            println(s"       -> Run (${r + 1}/$repetitions)${if (r < warmupReps) " [WARM-UP]" else ""}... [Total: ${formatTime(enigMapHistTotalTimes(r))}]")
            println(s"          (Prepare: ${formatTime(enigMapHistPrepTimes(r))} | Map construction: ${formatTime(enigMapHistConstructionTimes(r))} | Initialize: ${formatTime(enigMapHistInitTimes(r))} | Updates: ${formatTime(enigMapHistUpdateTimes(r))} | Readback: ${formatTime(enigMapHistReadbackTimes(r))})")

            val repStr = if (r < warmupReps) s"${r + 1}(warmup)" else (r + 1).toString
            val fwRep = new FileWriter(enigMapHistCsvFile, true)
            fwRep.write(s"EnigMap-HIST,$fileName,$repStr,${enigMapHistTotalTimes(r)},${enigMapHistPrepTimes(r)},${enigMapHistConstructionTimes(r)},${enigMapHistInitTimes(r)},${enigMapHistUpdateTimes(r)},${enigMapHistReadbackTimes(r)},$bitonicVersion\n")
            fwRep.close()
            forceGcAndCooldown()
          }

          val measuredTotals = enigMapHistTotalTimes.drop(warmupReps)
          val medianIdx = medianIndex(measuredTotals)
          val medTotal = measuredTotals(medianIdx)
          val medPrep = enigMapHistPrepTimes.drop(warmupReps)(medianIdx)
          val medConstruction = enigMapHistConstructionTimes.drop(warmupReps)(medianIdx)
          val medInit = enigMapHistInitTimes.drop(warmupReps)(medianIdx)
          val medUpdate = enigMapHistUpdateTimes.drop(warmupReps)(medianIdx)
          val medReadback = enigMapHistReadbackTimes.drop(warmupReps)(medianIdx)

          println(s"       [EnigMap-HIST Median of $measuredReps measured]: Total: ${formatTime(medTotal)}")
          val fwLog = new FileWriter(logFile, true)
          fwLog.write("\n=====================================================================\n")
          fwLog.write(s"Mode: EnigMap-HIST, Bitonic version: $bitonicVersion, Input: $fileName, Records: $totalRecords, Keys: $numUniqueKeys, PageSize: $enigMapHistPageSize ($repetitions runs: $warmupReps warm-up + $measuredReps measured)\n")
          fwLog.write(s"Median-Run Total       : ${formatTime(medTotal)}\n")
          fwLog.write(s"  - Input Preparation  : ${formatTime(medPrep)}\n")
          fwLog.write(s"  - EnigMap Construction: ${formatTime(medConstruction)}\n")
          fwLog.write(s"  - EnigMap Initialize : ${formatTime(medInit)}\n")
          fwLog.write(s"  - Record Updates     : ${formatTime(medUpdate)}\n")
          fwLog.write(s"  - Histogram Readback : ${formatTime(medReadback)}\n")
          fwLog.close()

          val fwMedian = new FileWriter(enigMapHistCsvFile, true)
          fwMedian.write(s"EnigMap-HIST,$fileName,Median,$medTotal,$medPrep,$medConstruction,$medInit,$medUpdate,$medReadback,$bitonicVersion\n")
          fwMedian.close()
        }

        // Memory cleanup moved completely out of the inner loops to prevent NullPointerException
        inputDataInts = null
        globalKeys = null
        expectedCountsMap = null
        groundTruthArr = null
        forceGcAndCooldown()
      }
    }
    
    println("\n====================================================================")
    println("All experiments completed! Log saved to: result_plot/benchmark_OHIST_log.txt")
    println(s"Raw result saved to: result_plot/benchmark_OHIST.csv, benchmark_Baseline.csv, and ${enigMapHistCsvFile.getName}")
    println("====================================================================")
  }
}
