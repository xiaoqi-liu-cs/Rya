package Rya

import java.io.PrintWriter
import scala.util.Random

object Main {
  def main(args: Array[String]): Unit = {
    // Config
    val minPower = sys.props.getOrElse("MIN_POWER", "19").toInt
    val maxPower = sys.props.getOrElse("MAX_POWER", "24").toInt
    val iterations = sys.props.getOrElse("ITERATIONS", "3").toInt
    val warmupSize = sys.props.getOrElse("WARMUP_SIZE", "131072").toInt
    val warmupLoops = sys.props.getOrElse("WARMUP_LOOPS", "5").toInt

    // Read and parse the EXTRA_TESTS property.
    val extraTestsStr = sys.props.getOrElse("EXTRA_TESTS", "")
    val extraTests = if (extraTestsStr.nonEmpty) {
      extraTestsStr.split(",").map(_.trim.toInt).toList
    } else {
      List.empty[Int]
    }

    println("=== Starting JVM JIT Warmup ===")
    for (_ <- 1 to warmupLoops) {
      val warmupData1 = Array.fill(warmupSize)(Random.nextLong())
      val warmupData2 = warmupData1.clone()
      ORSHUFFLE.run(warmupData1, 0, warmupSize)
      BitonicShuffle.run(warmupData2, 0, warmupSize)
    }
    println("=== Warmup complete, starting official Benchmark ===\n")

    // Increased column width for formatted labels (e.g., 1,000,000)
    println(f"${"Data Size N"}%-25s | ${"ORShuffle (s)"}%-15s | ${"Bitonic (s)"}%-15s")
    println("-" * 65)

    // Data string to save CSV results
    var csvOutput = "Label,N,ORShuffle_Time_s,Bitonic_Time_s\n"

    // Use "%,d" format to add thousand separators (e.g., 1,000,000) to labels
    val powerTests = (minPower to maxPower).map { k =>
      val n = 1 << k
      // Format the number with commas for better readability in the display label
      val formattedN = "%,d".format(n)
      (s"2^$k ($formattedN)", n)
    }.toList
    
    // Apply comma formatting to custom extra test labels as well
    val customTests = extraTests.map { n => 
      val formattedN = "%,d".format(n)
      (formattedN, n)
    }
    
    val allTests = powerTests ++ customTests

    for ((label, nSize) <- allTests) {
      val N = nSize
      val orTimes = new Array[Double](iterations)
      val bitonicTimes = new Array[Double](iterations)

      for (i <- 0 until iterations) {
        val data1 = Array.fill(N)(Random.nextLong())
        val data2 = data1.clone()

        System.gc()
        Thread.sleep(1000)
        val start1 = System.nanoTime()
        ORSHUFFLE.run(data1, 0, N)
        val end1 = System.nanoTime()
        orTimes(i) = (end1 - start1) / 1e9

        System.gc()
        Thread.sleep(1000)
        val start2 = System.nanoTime()
        BitonicShuffle.run(data2, 0, N)
        val end2 = System.nanoTime()
        bitonicTimes(i) = (end2 - start2) / 1e9
      }
      
      // Get the avarage
      val avgOR = orTimes.sum / iterations 
      val avgBitonic = bitonicTimes.sum / iterations
      
      // Print row
      println(f"$label%-25s | $avgOR%-15.3f | $avgBitonic%-15.3f")
      csvOutput += s"$label,$N,$avgOR,$avgBitonic\n"
    }

    new PrintWriter("benchmark_results.csv") { 
      write(csvOutput)
      close() 
    }
    println("\n=== Testing complete, results saved to benchmark_results.csv ===")
  }
}
