package Rya

// Spark dependencies
import org.apache.spark.rdd.RDD

// Handles dynamic formatting and printing based on different MapReduce Jobs for SoA structures
object PrintResult {

  // ===============================================================================================
  // Print execution times for every repetition
  // ===============================================================================================
  // `repStr` rather than an Int so the warm-up repetition can be shown as
  // "1(warmup)", exactly as it is written to result.csv.
  def printMetrics(repStr: String, ohistCpu: Double, oallocCpu: Double, ryaCpu: Double, 
                   reducerCpu: Double, totalWallClock: Double,
                   totalGCTime: Double, shuffleReadMB: Double, shuffleWriteMB: Double,
                   fetchWaitTime: Double, writeTime: Double, 
                   memSpillMB: Double, diskSpillMB: Double, serTimeSec: Double): Unit = {
    println("\n==========================================================")
    println(f"   PERFORMANCE METRICS (REP $repStr) ")
    println("==========================================================")
    println(Console.YELLOW + "[1] ALGORITHM CPU TIME (Parallel Average per Node)" + Console.RESET)
    println(f"    -  OHIST CPU               : $ohistCpu%.4f s")
    println(f"    -  OALLOC CPU              : $oallocCpu%.4f s")
    println(f"    => RYA CPU TOTAL           : $ryaCpu%.4f s")
    println(f"    -  REDUCER CPU TOTAL       : $reducerCpu%.4f s")
    println("----------------------------------------------------------")
    println(Console.GREEN + "[2] END-TO-END TIME" + Console.RESET)
    println(Console.GREEN + f"    => TOTAL WALL CLOCK        : $totalWallClock%.4f s" + Console.RESET)
    println("----------------------------------------------------------")
    println(Console.CYAN + "[3] NETWORK & I/O OVERHEAD (Sum across all Workers)" + Console.RESET)
    println(f"    -  Network Shuffle Read    : $shuffleReadMB%.2f MB")
    println(f"    -  Network Shuffle Write   : $shuffleWriteMB%.2f MB")
    println(f"    -  Shuffle Read Wait Time  : $fetchWaitTime%.4f s")
    println(f"    -  Shuffle Disk Write Time : $writeTime%.4f s")
    println("----------------------------------------------------------")
    println(Console.MAGENTA + "[4] JVM PRESSURE & SERIALIZATION (Sum across all Workers)" + Console.RESET)
    println(f"    -  Total JVM GC Time       : $totalGCTime%.4f s")
    println(f"    -  RPC Serialization Time  : $serTimeSec%.4f s")
    if (memSpillMB > 0 || diskSpillMB > 0) {
      println(Console.RED + f"    -  [!] Memory Spilled      : $memSpillMB%.2f MB")
      println(f"    -  [!] Disk Spilled        : $diskSpillMB%.2f MB" + Console.RESET)
    } else {
      println(f"    -  Memory/Disk Spill       : 0.00 MB (Perfect memory fit)")
    }
    println("==========================================================\n")
  }

  // ===============================================================================================
  // Print MEDIAN execution times
  // ===============================================================================================
  def printMedianMetrics(config: RyaConfig, measuredReps: Int, medianOHistCpu: Double, medianOAllocCpu: Double, medianRyaCpu: Double, 
                         medianReducerCpu: Double, medianTotalWallClock: Double,
                         medianGCTime: Double, medianShuffleRead: Double, medianShuffleWrite: Double,
                         medianFetchWait: Double, medianWriteTime: Double,
                         medianMemSpill: Double, medianDiskSpill: Double, medianSerTime: Double): Unit = {
    println("\n==========================================================")
    println(f"   MEDIAN RUN (by total time) OF $measuredReps MEASURED RUN(S)")
    if (config.repetitions > measuredReps)
      println(f"   (of ${config.repetitions} total; repetition 1 was a warm-up and is excluded)")
    println(f"   WORKERS = ${config.numWeavers} | JOB = ${config.jobType.toUpperCase} | OSORT = ${config.osortAlgo} | Alpha = ${config.alpha}")
    println("==========================================================")
    println(Console.YELLOW + "[1] MEDIAN ALGORITHM CPU TIME (Parallel Average)" + Console.RESET)
    println(f"    -  OHIST CPU               : $medianOHistCpu%.4f s")
    println(f"    -  OALLOC CPU              : $medianOAllocCpu%.4f s")
    println(f"    => RYA CPU TOTAL           : $medianRyaCpu%.4f s")
    println(f"    -  REDUCER CPU TOTAL       : $medianReducerCpu%.4f s")
    println("----------------------------------------------------------")
    println(Console.GREEN + "[2] MEDIAN END-TO-END TIME" + Console.RESET)
    println(Console.GREEN + f"    => TOTAL WALL CLOCK        : $medianTotalWallClock%.4f s" + Console.RESET)
    println("----------------------------------------------------------")
    println(Console.CYAN + "[3] MEDIAN NETWORK & I/O OVERHEAD (All Workers)" + Console.RESET)
    println(f"    -  Network Shuffle Read    : $medianShuffleRead%.2f MB")
    println(f"    -  Network Shuffle Write   : $medianShuffleWrite%.2f MB")
    println(f"    -  Shuffle Read Wait Time  : $medianFetchWait%.4f s")
    println(f"    -  Shuffle Disk Write Time : $medianWriteTime%.4f s")
    println("----------------------------------------------------------")
    println(Console.MAGENTA + "[4] MEDIAN JVM PRESSURE & SERIALIZATION (All Workers)" + Console.RESET)
    println(f"    -  Total JVM GC Time       : $medianGCTime%.4f s")
    println(f"    -  RPC Serialization Time  : $medianSerTime%.4f s")
    if (medianMemSpill > 0 || medianDiskSpill > 0) {
      println(Console.RED + f"    -  [!] Memory Spilled      : $medianMemSpill%.2f MB")
      println(f"    -  [!] Disk Spilled        : $medianDiskSpill%.2f MB" + Console.RESET)
    } else {
      println(f"    -  Memory/Disk Spill       : 0.00 MB (Perfect memory fit)")
    }
    println("==========================================================\n")
  }


  // ===============================================================================================
  // Print Reducer-Jobs result
  // ===============================================================================================
  def printJobResults(jobType: String, jobResultRDD: RDD[(Int, Array[String])], finalCollectedData: Array[(Int, Array[String])]): Unit = {
    
    println(Console.YELLOW + s"\n>>> First 20 Results of ${jobType.toUpperCase}:" + Console.RESET)
    // Fetch only 20 elements dynamically over the network! Extremely memory efficient.
    val sampleData = if (finalCollectedData.nonEmpty) finalCollectedData.take(20) 
                     else if (jobResultRDD != null) jobResultRDD.filter(_._1 != Int.MaxValue).take(20)
                     else Array.empty[(Int, Array[String])]
    
    // Skip printing if empty
    if (sampleData.isEmpty) return
    
    jobType.toLowerCase match {
      case "histogram" =>
        sampleData.foreach { record =>
          // Assuming Hist saves the count in the record array
          println(s"Word: ${record._2(0)} | Count: ${record._2(1)}")
        }
        
      case "globalsort" =>
        sampleData.foreach { record =>
          // record._1 = key, record._2 = String Array
          println(s"Sorted Key: ${record._1} | Data: ${record._2.mkString(",")}")
        }
      
      case "median" =>
        sampleData.foreach { record =>
          println(Console.GREEN + s"     >>> GLOBAL MEDIAN RECORD | Key: ${record._1} | Data: ${record._2.mkString(",")}" + Console.RESET)
        }
      
      case "invertedindex" =>
        // Filter out dummies dynamically for printing clarity
        val pureInvertedData = sampleData.filter(_._1 != Int.MaxValue)
        println(Console.CYAN + "      [Flat Stream Format] Displaying sorted sequential mapping (WordKey -> DocID):" + Console.RESET)
        pureInvertedData.foreach { record =>
          // Safely handles exact 2-column arrays
          val wordKey = record._1
          val docID = if (record._2.length > 0) record._2(0) else "ERR"
          println(s"      Word Key: $wordKey | DocID: $docID")
        }
        
      case "pagerank" =>
        // Filter out dummies dynamically for printing clarity
        val purePRData = sampleData.filter(_._1 != Int.MaxValue)
        purePRData.foreach { record =>
          // PageRank specifically accesses rank in record(1)
          println(f"Node ID: ${record._1} | PageRank Value: ${record._2(1).toDouble}%.6f")
        }
        
      case _ =>
        sampleData.foreach { record =>
          println(s"Key: ${record._1} | Record: ${record._2.mkString(",")}")
        }
    }
  }
}
