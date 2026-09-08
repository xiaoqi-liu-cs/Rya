package Rya

import java.io.{File, FileWriter}
import scala.util.Random

object Main {
  // [STAGE: Memory Management] - Forces Garbage Collection to ensure clean memory between test iterations to prevent OOM and GC pauses during timed runs.
  def forceGcAndCooldown(waitTimeMs: Long = 100): Unit = {
    val runtime = Runtime.getRuntime
    val usedMemoryBefore = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024)
    System.gc()
    System.runFinalization()
    Thread.sleep(waitTimeMs)
    val usedMemoryAfter = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024)
    println(s"          [JVM] GC: ${usedMemoryBefore}MB -> ${usedMemoryAfter}MB.")
  }

  // [STAGE: Utility Formatting] - Formats time output into readable minutes and seconds.
  def formatTime(seconds: Double): String = {
    val mins = (seconds / 60).toInt
    val secs = seconds % 60
    if (mins > 0) f"$mins m $secs%.3f s" else f"$secs%.3f s"
  }

  // [STAGE: Statistical Aggregation] - Calculates the average of an array of timings, with an option to trim extreme outliers.
  def calculateAverage(times: Array[Double], trim: Boolean): Double = {
    val n = times.length
    if (n == 0) return 0.0
    if (trim && n > 2) {
      (times.sum - times.max - times.min) / (n - 2)
    } else {
      times.sum / n
    }
  }

  // [STAGE: UI Formatting] - Formats the dataset size N into a readable string (e.g., "2^16 (65,536)").
  private def formatLabel(N: Int): String = {
    val formattedN = "%,d".format(N)
    val k = (math.log(N) / math.log(2)).round.toInt
    if (1 << k == N) s"2^$k ($formattedN)"
    else formattedN 
  }

def main(args: Array[String]): Unit = {
    val minPower = sys.props.getOrElse("MIN_POWER", sys.env.getOrElse("MIN_POWER", "10")).toInt
    val maxPower = sys.props.getOrElse("MAX_POWER", sys.env.getOrElse("MAX_POWER", "16")).toInt
    val iterations = sys.props.getOrElse("ITERATIONS", sys.env.getOrElse("ITERATIONS", "3")).toInt
    val queryCount = sys.props.getOrElse("QUERY_COUNT", sys.env.getOrElse("QUERY_COUNT", "100")).toInt
    val trimExtremes = sys.props.getOrElse("TRIM_EXTREMES", sys.env.getOrElse("TRIM_EXTREMES", "false")).toBoolean
    
    val algosStr = sys.props.getOrElse("SORT_ALGOS", sys.env.getOrElse("SORT_ALGOS", "bitonic,bucket,bucket_strict"))
    val sortAlgos = if (algosStr.trim.isEmpty) Array.empty[String] else algosStr.split(",").map(_.trim.toLowerCase)
    
    // [PAGE SIZE DYNAMIC CONFIG] Fetch PAGE_SIZES from system props
    val pageSizesStr = sys.props.getOrElse("PAGE_SIZES", sys.env.getOrElse("PAGE_SIZES", "4096"))
    val pageSizes = pageSizesStr.split(",").map(_.trim.toInt)
    
    // For PathORAM bucket-size & EnigMap-OBIN
    val Z = 4

    // [STAGE: Output File Initialization] - Prepares directories and headers for the CSV and text logs.
    val dir = new File("result_plot")
    if (!dir.exists()) dir.mkdirs()
    val logFile = new File("result_plot/benchmark_EnigMap_log.txt")
    val csvFile = new File("result_plot/benchmark_EnigMap.csv")

    val fwCsvInit = new FileWriter(csvFile, false)
    // >>> MODIFIED: [PAGE SIZE DYNAMIC CONFIG] Added PageSize and L_Page to CSV Header
    fwCsvInit.write("Algo,PageSize_B,L_Page,N,Total_Init_s,Total_Qry_s,Avg_Qry_ms,Total_Ins_s,Avg_Ins_ms,Total_PostQry_s,Avg_PostQry_ms,Is_Correct\n")
    fwCsvInit.close()

    println("====================================================================")
    println("      Starting EnigMap Benchmark (Detailed Time & Correctness)      ")
    println(s"      Settings: Z=$Z, Iterations=$iterations, Queries=$queryCount")
    println(s"      Algorithms to test: ${sortAlgos.mkString(", ")}")
    println(s"      Page Sizes to test: ${pageSizes.mkString(", ")} Bytes")
    println("====================================================================")

    println("\n" + Console.YELLOW + "=== Starting JIT Compiler Warmup ===" + Console.RESET)
    // [STAGE: JIT Compilation Warmup] - Executes mock initializations so JVM compiles bytecode to native machine code before actual timing starts.
    val warmupSize = 16384
    for (_ <- 1 to 3) {
      val warmupData = Array.fill(warmupSize)((Random.nextInt(), Random.nextInt()))
      val mapWarmup = new EnigMap(warmupData, Z, warmupSize)
      mapWarmup.initialize()
      mapWarmup.free() // Explicitly free memory for the warmup instance
    }
    forceGcAndCooldown(300)
    println(Console.YELLOW + "=== JIT Warmup Complete ===\n" + Console.RESET)

    val powerTests = (minPower to maxPower).map { k => 1 << k }.toList
    
    for (N <- powerTests) {
      val label = formatLabel(N)
      println(s"\n>>>> PROCESSING N = $label")
      println("--------------------------------------------------------------------")
      
      // [STAGE: Experimental Data Setup] - Generates Key-Value arrays and ground truth references for queries and insertions.
      val iterationData = (0 until iterations).map { _ =>
        val keys = Random.shuffle((1 to N).toList).toArray.map(_ * 10)
        val rawData = keys.map(k => (k, Random.nextInt()))
        
        val groundTruthStepA = rawData.toMap 
        val groundTruth = scala.collection.mutable.Map(rawData: _*)
        val testQueries = Array.fill(queryCount)(keys(Random.nextInt(N)))
        
        val insertKeys = new Array[Int](queryCount)
        for (idx <- 0 until queryCount) {
          val randType = Random.nextInt(4)
          insertKeys(idx) = randType match {
            case 0 => keys(Random.nextInt(N))                       // Update old
            case 1 => -Random.nextInt(1000) - 1                     // Insert leftmost
            case 2 => N * 10 + Random.nextInt(1000) + 1             // Insert rightmost
            case _ => keys(Random.nextInt(N)) + 5                   // Insert middle gap
          }
          groundTruth(insertKeys(idx)) = insertKeys(idx) * 10 
        }
        (rawData, groundTruthStepA, groundTruth, testQueries, insertKeys)
      }.toArray

      for (algo <- sortAlgos) {
        sys.props.put("SORT_ALGO", algo)

        for (pageSize <- pageSizes) {
          // Compute L_page externally for logging
          val L_Page = EnigMap.calculateOptimalLPage(pageSize, Z) // >>> MODIFIED: EnigMapUtils -> EnigMap
          println(s"\n     *** ALGORITHM: ${algo.toUpperCase} | PAGE_SIZE: $pageSize Bytes | L_PAGE: $L_Page***")
          
          val totalInitH = new Array[Double](iterations)
          val totalQryH = new Array[Double](iterations)
          val avgQryH = new Array[Double](iterations)
          val totalInsH = new Array[Double](iterations)
          val avgInsH = new Array[Double](iterations)
          val totalPostQryHArr = new Array[Double](iterations)
          val avgPostQryHArr = new Array[Double](iterations)
          
          var allCorrectH = true

          for (i <- 0 until iterations) {
            val (rawData, groundTruthStepA, groundTruth, testQueries, insertKeys) = iterationData(i)

            println(s"       Running EnigMap (Run ${i+1}/$iterations)...")
            forceGcAndCooldown(150) // Force GC *before* timing begins
            
            val maxCapacityForThisRun = N + queryCount + 5 
            
            // [PAGE SIZE DYNAMIC CONFIG] Inject pageSize into EnigMap
            var myEnigMap = new EnigMap(rawData.clone(), Z, maxCapacityForThisRun, pageSize)
            
            // [STAGE: Tree Initialization Timing] - Oblivious hybrid load
            val t0_H = System.currentTimeMillis()
            myEnigMap.initialize()
            val t1_H = System.currentTimeMillis()
            totalInitH(i) = (t1_H - t0_H) / 1000.0

            // =======================================================================
            // [STAGE: Verification Phase - Queries, Updates & Pass/Fail Printing]
            // =======================================================================
            var iterCorrH = true
          
            // Test A: Initial Search (Old Keys)
            var stepAPass = true
            val t2_H = System.currentTimeMillis()
            for (qKey <- testQueries) {
              val actual = myEnigMap.tree.SearchOrUpdate(qKey, newValue = -1, isUpdate = false)
              val expected = groundTruthStepA(qKey)
              if (actual != expected) {
                println(Console.RED + s"       [ERROR] Step A failed! Key=$qKey | Expected=$expected | Got=$actual" + Console.RESET)
                stepAPass = false
                iterCorrH = false
              }
            }
            val t3_H = System.currentTimeMillis()
           
            if (stepAPass) println(Console.GREEN + "       [PASS] Step A: Initial Tree Search (Old Keys)" + Console.RESET)
            else println(Console.RED + "       [FAIL] Step A: Initial Tree Search (Old Keys)" + Console.RESET)

            totalQryH(i) = (t3_H - t2_H) / 1000.0
            avgQryH(i) = (totalQryH(i) * 1000.0) / queryCount
          
            // Test B: Dynamic Oblivious Insertions
            val t4_H = System.currentTimeMillis()
            for (insKey <- insertKeys) {
              myEnigMap.tree.insert(insKey, insKey * 10) 
            }
            val t5_H = System.currentTimeMillis()
            println(Console.GREEN + s"       [PASS] Step B: Successfully Obliviously Inserted $queryCount New Keys" + Console.RESET)

            totalInsH(i) = (t5_H - t4_H) / 1000.0
            avgInsH(i) = (totalInsH(i) * 1000.0) / queryCount

            // Test C1: Search newly inserted keys (Data Integrity)
            val t6_H = System.currentTimeMillis()
            var stepC1Pass = true
            for (insKey <- insertKeys) {
              val actual = myEnigMap.tree.SearchOrUpdate(insKey, newValue = -1, isUpdate = false)
              val expected = groundTruth(insKey)
              if (actual != expected) {
                println(Console.RED + s"       [ERROR] Step C1 failed! Key=$insKey | Expected=$expected | Got=$actual" + Console.RESET)
                stepC1Pass = false
                iterCorrH = false
              }
            }
            val t7_H = System.currentTimeMillis()
            if (stepC1Pass) println(Console.GREEN + "       [PASS] Step C1: Search verification for Newly Inserted Keys" + Console.RESET)
            else println(Console.RED + "       [FAIL] Step C1: Search verification for Newly Inserted Keys" + Console.RESET)
          
            // Test C2: Search old keys to ensure tree structure wasn't corrupted
            val t8_H = System.currentTimeMillis()
            var stepC2Pass = true
            for (qKey <- testQueries) {
              val actual = myEnigMap.tree.SearchOrUpdate(qKey, newValue = -1, isUpdate = false)
              val expected = groundTruth(qKey)
              if (actual != expected) {
                println(Console.RED + s"       [ERROR] Step C2 failed! Tree corrupted. Key=$qKey | Expected=$expected | Got=$actual" + Console.RESET)
                stepC2Pass = false
                iterCorrH = false
              }
            }
            val t9_H = System.currentTimeMillis()
            if (stepC2Pass) println(Console.GREEN + "       [PASS] Step C2: Search verification for Old Keys (Tree Structure Integrity)" + Console.RESET)
            else println(Console.RED + "       [FAIL] Step C2: Search verification for Old Keys (Tree Structure Integrity)" + Console.RESET)

            val totalPostQryH = (t7_H - t6_H + t9_H - t8_H) / 1000.0
            val avgPostQryH = (totalPostQryH * 1000.0) / (2 * queryCount)
            totalPostQryHArr(i) = totalPostQryH
            avgPostQryHArr(i) = avgPostQryH

            allCorrectH = allCorrectH && iterCorrH
            val strHCurrent = if(allCorrectH) Console.GREEN + "Yes" + Console.RESET else Console.RED + "NO" + Console.RESET
            println(s"       [Result]: Correctness: $strHCurrent | Init Total: ${formatTime(totalInitH(i))}")
            println(s"       - Search Total: ${formatTime(totalQryH(i))} (Avg: ${avgQryH(i)} ms)")
            println(s"       - Insert Total: ${formatTime(totalInsH(i))} (Avg: ${avgInsH(i)} ms)")
            println(s"       - Post Search : ${formatTime(totalPostQryH)} (Avg: ${avgPostQryH} ms)")
          
            // [STAGE: Memory Cleanup] - Explicitly free massive ORAM arrays to prevent OOM
            myEnigMap.free()
            myEnigMap = null
          }
        
// [STAGE: Metric Averaging & Output Logging] - Compute averages and write outputs to CSV/Log
          val avgTotInitH = calculateAverage(totalInitH, trimExtremes)
          val avgQTotH = calculateAverage(totalQryH, trimExtremes)
          val avgQAvgH = calculateAverage(avgQryH, trimExtremes)
          val avgInsTotH = calculateAverage(totalInsH, trimExtremes)
          val avgInsAvgH = calculateAverage(avgInsH, trimExtremes)
          val avgPostQTotH = calculateAverage(totalPostQryHArr, trimExtremes)
          val avgPostQAvgH = calculateAverage(avgPostQryHArr, trimExtremes)
          
          val strH = if(allCorrectH) "Yes" else "NO"
          
          // Compute L_page externally for logging
          val computedLPage = EnigMap.calculateOptimalLPage(pageSize, Z) // >>> MODIFIED: EnigMapUtils -> EnigMap

          println(s"\n       [Average]: Init: ${formatTime(avgTotInitH)} | QryAvg: $avgQAvgH ms | InsAvg: $avgInsAvgH ms | Corr: $strH\n")

          val fwLog = new FileWriter(logFile, true)
          fwLog.write("\n=====================================================================\n")
          // >>> MODIFIED: [PAGE SIZE DYNAMIC CONFIG] Log now includes PageSize
          fwLog.write(s"SortAlgo: $algo, PageSize: $pageSize B (L_page: $computedLPage), N: $label, (over $iterations runs, trimmed: $trimExtremes)\n")
          fwLog.write(s"  Average Total Init  : ${formatTime(avgTotInitH)}\n")
          fwLog.write(s"  Query Total (${queryCount}x)  : ${formatTime(avgQTotH)}\n")
          fwLog.write(s"  Query Average       : $avgQAvgH ms\n")
          fwLog.write(s"  Insert Total (${queryCount}x) : ${formatTime(avgInsTotH)}\n")
          fwLog.write(s"  Insert Average      : $avgInsAvgH ms\n")
          fwLog.write(s"  Post Qry Total      : ${formatTime(avgPostQTotH)}\n")
          fwLog.write(s"  Post Qry Average    : $avgPostQAvgH ms\n")
          fwLog.write(s"  Tree Validity Check : $strH\n")
          fwLog.close()

          val fwCsv = new FileWriter(csvFile, true)
          // [PAGE SIZE DYNAMIC CONFIG] Append PageSize and L_page to CSV row
          fwCsv.write(s"$algo,$pageSize,$computedLPage,$N,$avgTotInitH,$avgQTotH,$avgQAvgH,$avgInsTotH,$avgInsAvgH,$avgPostQTotH,$avgPostQAvgH,$strH\n")
          fwCsv.close()
        } // End of pageSize loop
      } // End of algo loop
    }

    println("\n====================================================================")
    println("All experiments completed! Log saved to: /result_plot/benchmark_EnigMap_log.txt")
    println("====================================================================")
  }
}
