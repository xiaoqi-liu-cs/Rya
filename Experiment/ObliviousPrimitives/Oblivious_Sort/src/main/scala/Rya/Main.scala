package Rya

import java.io.PrintWriter
import scala.util.Random

object Main {
  
  // Label formatter: "2^20 (1,048,576)"
  private def formatLabel(N: Int): String = {
    val formattedN = "%,d".format(N)
    // Calculate k backward (N = 2^k)
    val k = (math.log(N) / math.log(2)).round.toInt
    if (1 << k == N) s"2^$k ($formattedN)"
    else formattedN 
  }

  // Internal function to verify if the array is correctly sorted in ascending order
  private def verifySort(arr: Array[Int], algoName: String): Unit = {
    var isCorrect = true
    var i = 0
    while (i < arr.length - 1 && isCorrect) {
      if (arr(i) > arr(i + 1)) {
        isCorrect = false
        println(s"[VERIFY ERROR] $algoName failed correctness check at index $i! (${arr(i)} > ${arr(i+1)})")
      }
      i += 1
    }
    if (isCorrect) {
      println(s"  -> [VERIFY SUCCESS] $algoName output is correctly sorted.")
    }
    // Only print on failure to avoid cluttering the benchmark output
  }

  def main(args: Array[String]): Unit = {
    // Config
    val minPower = sys.props.getOrElse("MIN_POWER", "16").toInt
    val maxPower = sys.props.getOrElse("MAX_POWER", "21").toInt
    val iterations = sys.props.getOrElse("ITERATIONS", "3").toInt
    val warmupSize = sys.props.getOrElse("WARMUP_SIZE", "65536").toInt
    val warmupLoops = sys.props.getOrElse("WARMUP_LOOPS", "3").toInt
    val checkCorrectness = sys.props.getOrElse("CHECK_CORRECTNESS", "true").toBoolean
    val testStrict = sys.props.getOrElse("TEST_STRICT", "true").toBoolean

    // Automatically setting Z based on the CCS'20 paper.
    // The paper proves that Z is a statistical security parameter. 
    // Setting Z=512 ensures an overflow failure probability of e^-85 (e^(Z/6)) for most reasonable values of N.
    val Z = 512

    val extraTestsStr = sys.props.getOrElse("EXTRA_TESTS", "")
    val extraTests = if (extraTestsStr.nonEmpty) {
      extraTestsStr.split(",").map(_.trim.toInt).toList
    } else {
      List.empty[Int]
    }

    println("=== Starting JVM JIT Warmup ===")
    for (_ <- 1 to warmupLoops) {
      // Switched back to unbounded Random.nextInt()
      val warmupData1 = Array.fill(warmupSize)(Random.nextInt())
      val warmupData2 = warmupData1.clone()
      
      BitonicSort.sort(warmupData1)
      BucketObliviousSort.sort(warmupData2, Z)
      
      // Conditional Strict warmup
      if (testStrict) {
        val warmupData3 = warmupData1.clone()
        BucketObliviousSort_Strict.sort(warmupData3, Z) 
      }
    }
    println(s"=== Warmup complete (Z=$Z Auto-Configured), starting official Benchmark ===\n")

    // Adjusted header format
    // Conditional Header based on testStrict
    if (testStrict) {
      println(f"${"Dataset Shape"}%-20s | ${"Bitonic (s)"}%-12s | ${"Bucket Local(s)"}%-15s | ${"Bucket Strict(s)"}%-15s")
      println("-" * 72)
    } else {
      println(f"${"Dataset Shape"}%-20s | ${"Bitonic (s)"}%-12s | ${"Bucket Local(s)"}%-15s")
      println("-" * 52)
    }
    var csvOutput = if (testStrict) {
      "Label,N,Bitonic_Time_s,Bucket_Local_Time_s,Bucket_Strict_Time_s\n"
    } else {
      "Label,N,Bitonic_Time_s,Bucket_Local_Time_s\n"
    }

    val powerTests = (minPower to maxPower).map { k => 1 << k }.toList
    val allTests = (powerTests ++ extraTests).sorted

    for (N <- allTests) {
      val label = formatLabel(N)
      
      // Timer arrays
      val bitonicTimes = new Array[Double](iterations)
      val bucketTimes = new Array[Double](iterations)
      val strictTimes = if (testStrict) new Array[Double](iterations) else Array.empty[Double]

      if (checkCorrectness) {
         var testData1 = Array.fill(N)(Random.nextInt())
         var testData2 = testData1.clone()
         
         BitonicSort.sort(testData1)
         BucketObliviousSort.sort(testData2, Z)
         
         println(s"\n--- Verifying Correctness for N = $N ---")
         verifySort(testData1, "BitonicSort")
         verifySort(testData2, "BucketObliviousSort (Local)")

         // Conditional Validation
         if (testStrict) {
           var testData3 = testData1.clone()
           BucketObliviousSort_Strict.sort(testData3, Z)
           verifySort(testData3, "BucketObliviousSort_Strict")
           testData3 = null
         }
         println("-" * 72)
         
         testData1 = null
         testData2 = null
      }

      for (i <- 0 until iterations) {
      
        // --- Bitonic Sort Benchmark ---
        var data1 = Array.fill(N)(Random.nextInt())
        
        val start1 = System.nanoTime()
        BitonicSort.sort(data1)
        val end1 = System.nanoTime()
        bitonicTimes(i) = (end1 - start1) / 1e9
        
        data1 = null
        System.gc()
        Thread.sleep(1000)
        
        // --- Bucket Sort Benchmark (Local) ---
        var data2 = Array.fill(N)(Random.nextInt())
        
        val start2 = System.nanoTime()
        BucketObliviousSort.sort(data2, Z)
        val end2 = System.nanoTime()
        bucketTimes(i) = (end2 - start2) / 1e9
        
        data2 = null
        System.gc()
        Thread.sleep(1000)

        // ==================================================
        // Conditional Benchmark for Strict Bucket
        if (testStrict) {
          var data3 = Array.fill(N)(Random.nextInt())
          
          val start3 = System.nanoTime()
          BucketObliviousSort_Strict.sort(data3, Z)
          val end3 = System.nanoTime()
          strictTimes(i) = (end3 - start3) / 1e9
          
          data3 = null
          System.gc()
          Thread.sleep(1000)
        }
        // ==================================================
      }
      
      val avgBitonic = bitonicTimes.sum / iterations 
      val avgBucket = bucketTimes.sum / iterations
      
      // Conditional Output generation
      if (testStrict) {
        val avgStrict = strictTimes.sum / iterations 
        println(f"$label%-20s | $avgBitonic%-12.3f | $avgBucket%-15.3f | $avgStrict%-15.3f")
        csvOutput += s"$label,$N,$avgBitonic,$avgBucket,$avgStrict\n"
      } else {
        println(f"$label%-20s | $avgBitonic%-12.3f | $avgBucket%-15.3f")
        csvOutput += s"$label,$N,$avgBitonic,$avgBucket\n"
      }
    }

    new PrintWriter("sorting_benchmark_results.csv") { 
      write(csvOutput)
      close() 
    }
    println("\n=== Testing complete, results saved to sorting_benchmark_results.csv ===")
  }
}
