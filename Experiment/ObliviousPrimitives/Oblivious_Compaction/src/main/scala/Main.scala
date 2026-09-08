package Rya

import scala.util.Random

object Main {
  // Pack Key and Location into a single Long (High 32 bits = Key, Low 32 bits = Location)
  def makePair(key: Int, loc: Int): Long = (key.toLong << 32) | (loc.toLong & 0xFFFFFFFFL)
  def getKey(pair: Long): Int = (pair >>> 32).toInt
  def getLoc(pair: Long): Int = pair.toInt

  // Helper method to visually print the array. 
  // Prints the key if valid, or "_" if it's a Dummy element.
  def printArray(prefix: String, D: Array[Long]): Unit = {
    val elements = D.map { pair =>
      val k = getKey(pair)
      if (k == -1) "_" else k.toString
    }
    println(f"$prefix%-18s: ${elements.mkString("[", ", ", "]")}")
  }

  // Extracted the 4 visual cross-experiments into a dedicated method
def runVisualExamples(validRatio: Double): Unit = {
    println("======== Visual Example Run (N = 32) ========")
    val exampleN = 20
    val exOriginalData = new Array[Long](exampleN)
    val exValidItemFlags = new Array[Int](exampleN)

    // Initialize example data
    for (i <- 0 until exampleN) {
      val isKey = if (Random.nextDouble() < validRatio) 1 else 0
      exValidItemFlags(i) = isKey
      val key = if (isKey == 1) Random.nextInt(89) + 10 else -1 
      exOriginalData(i) = makePair(key, i)
    }
    
    printArray("Original Data", exOriginalData)
    println("-" * 75)

    // Helper to run one specific cross-test
    def runCrossTest(name: String, fwdAlgo: String, revAlgo: String): Unit = {
      println(s"--- Experiment: $name ---")
      val data = exOriginalData.clone()
      val flags = exValidItemFlags.clone()
      
      // Set prop and run Forward
      sys.props.put("OCOMPACT_ALGO", fwdAlgo)
      OCompact.run(data, flags, exampleN)
      printArray("After Forward", data)
      
      // Set prop and run Reverse
      sys.props.put("OCOMPACT_ALGO", revAlgo)
      ReverseOCompact.run(data, exampleN)
      printArray("After Reverse", data)
      
      val keysRestored = data.map(getKey).sameElements(exOriginalData.map(getKey))
      println(s"Keys Restored Perfectly? $keysRestored\n")
    }

    // 1. tight + reverseTight
    runCrossTest("TightCompact + ReverseTightCompact", "tight", "tight")
    // 2. tight + reverseOR
    runCrossTest("TightCompact + ReverseORCompact", "tight", "orcompact")
    // 3. OR + reverseTight
    runCrossTest("ORCompact + ReverseTightCompact", "orcompact", "tight")
    // 4. OR + reverseOR
    runCrossTest("ORCompact + ReverseORCompact", "orcompact", "orcompact")

    println("=============================================\n")
  }

  // JIT Warmup to prevent initial compilation overhead from skewing results
def warmupJIT(validRatio: Double): Unit = {
    println("======== Warming up JIT Compiler ========")
    val n = 1024
    val data = new Array[Long](n)
    val flags = new Array[Int](n)
    for (_ <- 1 to 50) {
      for (i <- 0 until n) {
        flags(i) = if (Random.nextDouble() < validRatio) 1 else 0
        data(i) = makePair(if (flags(i) == 1) 123 else -1, i)
      }
      
      // Warmup ORCompact
      sys.props.put("OCOMPACT_ALGO", "orcompact")
      OCompact.run(data.clone(), flags.clone(), n)
      ReverseOCompact.run(data.clone(), n)

      // Warmup TightCompact
      sys.props.put("OCOMPACT_ALGO", "tight")
      OCompact.run(data.clone(), flags.clone(), n)
      ReverseOCompact.run(data.clone(), n)
    }
    System.gc() // Clean up warmup garbage
    Thread.sleep(100)
    println("======== Warmup Complete ========\n")
  }

  def main(args: Array[String]): Unit = {
    val minPower = sys.props.getOrElse("MIN_POWER", "10").toInt
    val maxPower = sys.props.getOrElse("MAX_POWER", "22").toInt
    val validRatio = sys.props.getOrElse("VALID_RATIO", "0.1").toDouble
    val repetitions = sys.props.getOrElse("REPETITIONS", "1").toInt

    // Run visual examples
    runVisualExamples(validRatio)

    // Run JIT warmup
    warmupJIT(validRatio)


    // ======================================================================================
    println(s"======== Starting Benchmarks (ORC: ORCompact, TC: TightCompact) ========")
    println(f"${"N Size"}%-13s | ${"ORC Fwd(s)"}%-10s | ${"Check"}%-8s | ${"ORC Rev(s)"}%-10s | ${"Restore?"}%-8s | ${"TC Fwd(s)"}%-10s | ${"Check"}%-8s | ${"TC Rev(s)"}%-10s | ${"Restore?"}%-8s")
    println("-" * 115)

    // Fetch and parse the comma-separated sizes from the EXTRA_TEST
    val extraTestStr = sys.props.getOrElse("EXTRA_TEST", "")
    val extraTests = if (extraTestStr.nonEmpty) extraTestStr.split(",").map(_.trim.toInt).toList else List.empty[Int]
    
    // Combine standard 2^k sizes with the newly added extra arbitrary sizes
    // We store tuples of (Size N, String Label) to seamlessly print them in the benchmark
    val testSizes = (minPower to maxPower).map(k => (1 << k, s"2^$k")).toList ++ extraTests.map(n => (n, n.toString))

    for ((n, nLabel) <- testSizes) {
      // Initialize arrays directly with n instead of 1<<k
      var originalData = new Array[Long](n)
      var validItemFlags = new Array[Int](n)

      // 1. Initialize <key, location> pairs
      for (i <- 0 until n) {
        val isKey = if (Random.nextDouble() < validRatio) 1 else 0
        validItemFlags(i) = isKey
        
        // -1 represents a Dummy element
        val key = if (isKey == 1) Random.nextInt(1000000) else -1 
        originalData(i) = makePair(key, i)
      }

      val validKeyCount = validItemFlags.sum
      // `nLabel` is already defined in the tuple from the modified loop above

      // Variables to accumulate times and track status for ORCOMPACT
      var totalOrcFwd = 0.0
      var totalOrcRev = 0.0
      var orcFwdCheckStatus = "Pass"
      var orcRestored = true

      // =========================================================================
      // ALGORITHM 1: ORCOMPACT 
      // =========================================================================
      sys.props.put("OCOMPACT_ALGO", "orcompact")

      for (_ <- 1 to repetitions) {
        var currentData = originalData.clone()
        var currentFlags = validItemFlags.clone()
        
        // ORC Forward
        val start1 = System.nanoTime()
        OCompact.run(currentData, currentFlags, n)
        val end1 = System.nanoTime()
        totalOrcFwd += (end1 - start1) / 1e9

        // Safety Check
        var forwardValid = true
        for (i <- 0 until n) {
          val currentKey = getKey(currentData(i))
          if (i < validKeyCount && currentKey == -1) forwardValid = false
          if (i >= validKeyCount && currentKey != -1) forwardValid = false
        }
        if (!forwardValid) orcFwdCheckStatus = "FAIL"

        // ORC Reverse
        val start2 = System.nanoTime()
        ReverseOCompact.run(currentData, n)
        val end2 = System.nanoTime()
        totalOrcRev += (end2 - start2) / 1e9

        // Final Verification
        if (!java.util.Arrays.equals(currentData, originalData)) orcRestored = false

        // Release memory and force GC to prevent Old Gen bloat and GC Pauses
        currentData = null
        currentFlags = null
        System.gc()
        Thread.sleep(10) // Small window for GC threads to work
      }


      // Variables to accumulate times and track status for TIGHTCOMPACT
      var totalTcFwd = 0.0
      var totalTcRev = 0.0
      var tcFwdCheckStatus = "Pass"
      var tcRestored = true

      // =========================================================================
      // ALGORITHM 2: TIGHTCOMPACT 
      // =========================================================================
      sys.props.put("OCOMPACT_ALGO", "tight")

      for (_ <- 1 to repetitions) {
        var currentData = originalData.clone()
        var currentFlags = validItemFlags.clone()

        // TC Forward
        val start3 = System.nanoTime()
        OCompact.run(currentData, currentFlags, n)
        val end3 = System.nanoTime()
        totalTcFwd += (end3 - start3) / 1e9

        // Safety Check
        var forwardValid = true
        for (i <- 0 until n) {
          val currentKey = getKey(currentData(i))
          if (i < validKeyCount && currentKey == -1) forwardValid = false
          if (i >= validKeyCount && currentKey != -1) forwardValid = false
        }
        if (!forwardValid) tcFwdCheckStatus = "FAIL"

        // TC Reverse
        val start4 = System.nanoTime()
        ReverseOCompact.run(currentData, n)
        val end4 = System.nanoTime()
        totalTcRev += (end4 - start4) / 1e9

        // Final Verification
        if (!java.util.Arrays.equals(currentData, originalData)) tcRestored = false

        // Force GC cleanup
        currentData = null
        currentFlags = null
        System.gc()
        Thread.sleep(10)
      }

      // Calculate Averages
      val avgOrcFwd = totalOrcFwd / repetitions
      val avgOrcRev = totalOrcRev / repetitions
      val avgTcFwd = totalTcFwd / repetitions
      val avgTcRev = totalTcRev / repetitions

      println(f"$nLabel%-13s | $avgOrcFwd%-10.2f | $orcFwdCheckStatus%-8s | $avgOrcRev%-10.2f | $orcRestored%-8s | $avgTcFwd%-10.2f | $tcFwdCheckStatus%-8s | $avgTcRev%-10.2f | $tcRestored%-8s")
      
      // Cleanup original arrays before next exponential size allocation
      originalData = null
      validItemFlags = null
      System.gc()
      Thread.sleep(50)
    }
    println("=== Validation Complete ===")
  }
}
