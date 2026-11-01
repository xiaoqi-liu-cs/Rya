package Rya

import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

class RyaMetrics {  
  var olabelOsortTime: Long = 0L
  var olabelRestTime: Long = 0L
  var obinsumTime: Long = 0L

  var oalignOsortTime: Long = 0L
  var oalignRevCompactTime: Long = 0L
  var oalignRestTime: Long = 0L
}

object Main {

  // ===============================================================================================
  // JIT warmup.
  // Both extremes (all-identical and random) are exercised
  // Disable with -DJIT_WARMUP=false to reproduce the
  // ===============================================================================================
  def runJITWarmup(): Unit = {
    // Same batchSize == numUniqueKeys shape as the real run, scaled down to keep warmup cheap.
    val warmupKeys = 1 << 13          // 8192 unique keys
    val warmupRows = warmupKeys * 4   // 4 batches
    val rnd = new scala.util.Random(42)

    val uniformData   = Array.fill(warmupRows)(rnd.nextInt(warmupKeys))
    val identicalData = new Array[Int](warmupRows) // every record carries key 0
    val warmupGlobalKeys = (0 until warmupKeys).toArray

    println(Console.YELLOW + "[JIT] Warming up OHIST (random + identical) ..." + Console.RESET)
    var it = 0
    while (it < 5) {
      // runOHIST copies each batch out of rawData before sorting, so the inputs stay intact.
      OHIST.runOHIST(uniformData, warmupKeys, warmupGlobalKeys, null)
      OHIST.runOHIST(identicalData, warmupKeys, warmupGlobalKeys, null)
      it += 1
    }

    // Return the heap to a known state so the measured run does not inherit warmup garbage.
    System.gc()
    System.runFinalization()
    System.gc()
    println(Console.YELLOW + "[JIT] Warmup complete." + Console.RESET)
  }

  def main(args: Array[String]): Unit = {
    // ===============================================================================================
    // 1. Load neccessary arguments
    val inputFileName = sys.props.getOrElse("INPUT_FILE", "Weaver_0.csv")
    val keyColumnName = sys.props.getOrElse("KEY_COLUMN_NAME", "id")
    // ===============================================================================================
  
    // ===============================================================================================
    // 2. Load Data & All Static Configurations from build.sbt
    println("==========================================================")
    println("   RYA Oblivious Histogram Creation (OHIST)       ")
    println("==========================================================")
    println(s"[DataLoader] Reading from ${inputFileName} ...")
    
    val (inputDataInts, globalKeys, numUniqueKeys) = DataLoader.loadCsvData(inputFileName, keyColumnName)
    if (inputDataInts.isEmpty) return
    
    val config = RyaConfig.load(inputDataInts.length, numUniqueKeys)
   
    println("----------------------------------------------------------")
    println(s"[Config] Key Column Name    : ${config.keyColumnName}")
    println(s"[Config] Num Records (n)    : ${inputDataInts.length}")
    println(s"[Config] Num Unique Keys(k) : $numUniqueKeys")
    println(s"[Config] Batch Size (B)     : ${config.batchSize}")
    println(s"[Config] Num Batches        : ${config.numBatches}")
    println(s"[Config] Sort Algo          : ${config.sortAlgo.toUpperCase}")
    // BITONIC_VERSION (OSORT_ALGO=bitonic only): the sorts of OLABEL and OALIGN, as in Rya_Jobs.
    println(s"[Config] Bitonic Version    : " + (if (config.sortAlgo != "bitonic") "-"
            else if (RecursiveBitonicSort.enabled) "RECURSIVE" else "PADDED"))
    println(s"[Config] OCompact Algo      : ${config.ocompactAlgo.toUpperCase}")
    println("----------------------------------------------------------")
    // =============================================================================================== 
    
    // ===============================================================================================
    // 3. JIT warmup (before any timer starts)
    // ===============================================================================================
    if (sys.props.getOrElse("JIT_WARMUP", "true").toBoolean) {
      runJITWarmup()
    }

    // Record the time duration of the program
    val dateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    val startDateTime = LocalDateTime.now()
    println(Console.GREEN + s"\n>>> Program Started at: ${startDateTime.format(dateFormatter)}" + Console.RESET)

    // ===============================================================================================
    // 4. Start of time recording
    val startTime = System.nanoTime()
    val metrics = new RyaMetrics()

    // ===============================================================================================
    // Call RYA protocol
    val finalHist = runRyaProtocol(inputDataInts, config.batchSize, globalKeys, metrics)
    
    // ===============================================================================================
    // Show results
    println("\n\n==========================================================")
    println("   Final Global Histogram Result (Weaver Summary)         ")
    println("==========================================================")
    
    finalHist.take(20).foreach { case (k, count) => 
      println(f"  -> Key: $k%-8d | Count: $count%-8d")
    }
    println("  ... (rest truncated for display)")

    val totalCount = finalHist.map(_._2).sum
    println("----------------------------------------------------------")
    println(Console.GREEN + s"INTEGRITY CHECK: Source Records: ${inputDataInts.length} -> Histogram Counted: $totalCount" + Console.RESET)
    println("==========================================================")
    
    // ===============================================================================================    
    // End of time recording
    val endTime = System.nanoTime()
    val durationMs = (endTime - startTime) / 1e6
    val durationSec = durationMs / 1000.0
    println(Console.GREEN + s"\n>>> RYA Protocol Finished." + Console.RESET)
    println(Console.GREEN + f">>> Total Execution Time: $durationMs%.2f ms ($durationSec%.4f s)" + Console.RESET)
    
    println("\n==========================================================")
    println("   Detailed Performance Metrics            ")
    println("==========================================================")
    println(f"  - 1-1. OLABEL (OSORT)      : ${metrics.olabelOsortTime / 1e9}%.4f s")
    println(f"  - 1-2. OLABEL (Rest)       : ${metrics.olabelRestTime / 1e9}%.4f s")
    println(f"  - 2.   OBINSUM (OCNT)      : ${metrics.obinsumTime / 1e9}%.4f s")
    println(f"  - 3-1. OALIGN (OSORT)      : ${metrics.oalignOsortTime / 1e9}%.4f s")
    println(f"  - 3-2. OALIGN (RevCompact) : ${metrics.oalignRevCompactTime / 1e9}%.4f s")
    println(f"  - 3-3. OALIGN (Rest)       : ${metrics.oalignRestTime / 1e9}%.4f s")
    println("==========================================================")
    // ===============================================================================================

    // ===============================================================================================
    // 5. Save RYA Output
    // DataLoader.saveOutput(finalHist, config.inputFile)
    // ===============================================================================================
  }

  def runRyaProtocol(inputData: Array[Int], batchSize: Int, globalKeys: Array[Int], metrics: RyaMetrics): Array[(Int, Int)] = {
    // Call RYA Protocol
    val histogram = OHIST.runOHIST(inputData, batchSize, globalKeys, metrics)
    
    histogram
  }
}
