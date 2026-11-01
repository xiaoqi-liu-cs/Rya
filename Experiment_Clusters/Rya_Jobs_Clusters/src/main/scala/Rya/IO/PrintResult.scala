package Rya

// Spark dependencies
import org.apache.spark.rdd.RDD

/**
 * One phase of the pipeline, measured as three DISJOINT parts.
 *
 *   in  - "consume shuffle input": pulling records out of the Spark shuffle reader, i.e. the
 *         deserialisation the framework charges to this phase. It is NOT algorithm work, and the
 *         four baselines deserialise very different amounts of data (a Rya reducer receives
 *         alpha*N/R records while a weaver receives only N/W), so mixing it into the CPU column
 *         makes the arms incomparable.
 *   cpu - the algorithm itself: total - in - out. This is the column to compare across baselines.
 *   out - "output build": materialising the tuples the shuffle writer will consume.
 *
 * `total` is what the phase accumulator measured before this breakdown existed, so the old numbers
 * remain reproducible as the TOTAL column.
 */
case class PhaseTime(name: String, in: Double, cpu: Double, out: Double) {
  def total: Double = in + cpu + out
}

// Handles dynamic formatting and printing based on different MapReduce Jobs for SoA structures
object PrintResult {
  // Every rule in this file is RULE_W columns wide. The phase table sets that width: 4 of indent
  // plus a 12-column label plus four 13-column fields is 68, so the outer banners match it and
  // the block reads as one box instead of two of different widths.
  private final val RULE_W: Int = 68
  private final val RULE_EQ: String = "=" * RULE_W
  private final val RULE_DASH: String = "-" * RULE_W
  // ===============================================================================================
  // The uniform phase table. All four baselines print exactly these columns, so the CPU column can
  // be read straight down and straight across:
  //
  //   shuffle-in : pulling records out of the Spark shuffle reader (deserialisation). NOT algorithm
  //                work, and the four arms deserialise very different amounts of data, so mixing it
  //                into CPU would make them incomparable.
  //   CPU        : the algorithm itself = TOTAL - shuffle-in - build-out. THIS is the column to
  //                compare across baselines.
  //   build-out  : materialising the tuples the shuffle writer consumes.
  //   TOTAL      : the sum, i.e. exactly what the phase accumulator measured before the breakdown
  //                existed, so older numbers still line up with this column.
  // ===============================================================================================
  private def phaseRow(label: String, in: Double, cpu: Double, out: Double, total: Double,
                       highlight: Boolean = false): Unit = {
    // Built plainly first: an ANSI escape inserted mid-string would count towards the field widths
    // and break the alignment, so the colour is applied to the finished line.
    val line = f"    $label%-12s ${in}%10.4f s ${cpu}%10.4f s ${out}%10.4f s ${total}%10.4f s"
    println(if (highlight) Console.YELLOW + line + Console.RESET else line)
  }

  private def printPhaseBlock(phases: Seq[PhaseTime], reducer: PhaseTime): Unit = {
    println(Console.YELLOW + "[1] ALGORITHM TIME (Parallel Average per Node)" + Console.RESET)
    println(f"    ${"PHASE"}%-12s ${"shuffle-in"}%12s ${"CPU"}%12s ${"build-out"}%12s ${"TOTAL"}%12s")
    println("    " + "-" * (RULE_W - 4))
    for (p <- phases) phaseRow(p.name, p.in, p.cpu, p.out, p.total)
    // With a single protocol phase the subtotal would just repeat that row, so it is skipped.
    if (phases.size > 1)
      phaseRow("PROTOCOL", phases.map(_.in).sum, phases.map(_.cpu).sum,
               phases.map(_.out).sum, phases.map(_.total).sum, highlight = true)
    if (phases.nonEmpty) println("    " + "-" * (RULE_W - 4))
    phaseRow(reducer.name, reducer.in, reducer.cpu, reducer.out, reducer.total)
    println("    " + "=" * (RULE_W - 4))
    phaseRow("ALL PHASES", phases.map(_.in).sum + reducer.in, phases.map(_.cpu).sum + reducer.cpu,
             phases.map(_.out).sum + reducer.out, phases.map(_.total).sum + reducer.total,
             highlight = true)
  }

  // ===============================================================================================
  // `repStr` rather than an Int so the warm-up repetition can be shown as
  // "1(warmup)", exactly as it is written to result.csv.
  def printMetrics(repStr: String, phases: Seq[PhaseTime], reducer: PhaseTime, totalWallClock: Double,
                   totalGCTime: Double, shuffleReadMB: Double, shuffleWriteMB: Double,
                   fetchWaitTime: Double, writeTime: Double,
                   memSpillMB: Double, diskSpillMB: Double, serTimeSec: Double): Unit = {
    println("\n" + RULE_EQ)
    println(f"   PERFORMANCE METRICS (REP $repStr) ")
    println(RULE_EQ)
    printPhaseBlock(phases, reducer)
    println(RULE_DASH)
    println(Console.GREEN + "[2] END-TO-END TIME" + Console.RESET)
    println(Console.GREEN + f"    => TOTAL WALL CLOCK        : $totalWallClock%.4f s" + Console.RESET)
    println(RULE_DASH)
    println(Console.CYAN + "[3] NETWORK & I/O OVERHEAD (Sum across all Workers)" + Console.RESET)
    println(f"    -  Network Shuffle Read    : $shuffleReadMB%.2f MB")
    println(f"    -  Network Shuffle Write   : $shuffleWriteMB%.2f MB")
    println(f"    -  Shuffle Read Wait Time  : $fetchWaitTime%.4f s")
    println(f"    -  Shuffle Disk Write Time : $writeTime%.4f s")
    println(RULE_DASH)
    println(Console.MAGENTA + "[4] JVM PRESSURE & SERIALIZATION (Sum across all Workers)" + Console.RESET)
    println(f"    -  Total JVM GC Time       : $totalGCTime%.4f s")
    println(f"    -  RPC Serialization Time  : $serTimeSec%.4f s")
    if (memSpillMB > 0 || diskSpillMB > 0) {
      println(Console.RED + f"    -  [!] Memory Spilled      : $memSpillMB%.2f MB")
      println(f"    -  [!] Disk Spilled        : $diskSpillMB%.2f MB" + Console.RESET)
    } else {
      println(f"    -  Memory/Disk Spill       : 0.00 MB (Perfect memory fit)")
    }
    println(RULE_EQ + "\n")
  }

  // ===============================================================================================
  // Print MEDIAN execution times
  // ===============================================================================================
  def printMedianMetrics(config: RyaConfig, measuredReps: Int, phases: Seq[PhaseTime], reducer: PhaseTime,
                         medianTotalWallClock: Double,
                         medianGCTime: Double, medianShuffleRead: Double, medianShuffleWrite: Double,
                         medianFetchWait: Double, medianWriteTime: Double,
                         medianMemSpill: Double, medianDiskSpill: Double, medianSerTime: Double): Unit = {
    println("\n" + RULE_EQ)
    println(f"   MEDIAN PERFORMANCE METRICS over $measuredReps measured repetition(s)")
    println(RULE_EQ)
    printPhaseBlock(phases, reducer)
    println(RULE_DASH)
    println(Console.GREEN + "[2] END-TO-END TIME" + Console.RESET)
    println(Console.GREEN + f"    => TOTAL WALL CLOCK        : $medianTotalWallClock%.4f s" + Console.RESET)
    println(RULE_DASH)
    println(Console.CYAN + "[3] NETWORK & I/O OVERHEAD (Sum across all Workers)" + Console.RESET)
    println(f"    -  Network Shuffle Read    : $medianShuffleRead%.2f MB")
    println(f"    -  Network Shuffle Write   : $medianShuffleWrite%.2f MB")
    println(f"    -  Shuffle Read Wait Time  : $medianFetchWait%.4f s")
    println(f"    -  Shuffle Disk Write Time : $medianWriteTime%.4f s")
    println(RULE_DASH)
    println(Console.MAGENTA + "[4] JVM PRESSURE & SERIALIZATION (Sum across all Workers)" + Console.RESET)
    println(f"    -  Total JVM GC Time       : $medianGCTime%.4f s")
    println(f"    -  RPC Serialization Time  : $medianSerTime%.4f s")
    if (medianMemSpill > 0 || medianDiskSpill > 0) {
      println(Console.RED + f"    -  [!] Memory Spilled      : $medianMemSpill%.2f MB")
      println(f"    -  [!] Disk Spilled        : $medianDiskSpill%.2f MB" + Console.RESET)
    } else {
      println(f"    -  Memory/Disk Spill       : 0.00 MB (Perfect memory fit)")
    }
    println(RULE_EQ + "\n")
  }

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
      case "histogram" | RyaConfig.HISTOGRAM_K_N =>
        sampleData.foreach { record =>
          // Assuming Hist saves the count in the record array
          println(s"Word: ${record._2(0)} | Count: ${record._2(1)}")
        }
        
      case "globalsort" =>
        sampleData.foreach { record =>
          // record._1 = key, record._2 = String Array
          println(s"Sorted Key: ${record._1} | Data: ${record._2.mkString(",")}")
        }
      
      case "median" | "perkeymedian" =>
        // One row per DISTINCT KEY: the median of the values that key carries. The dummy slots that
        // keep every reducer's output volume constant have already been filtered out above.
        println(Console.CYAN + "      [Per-Key Median] one row per distinct key:" + Console.RESET)
        sampleData.foreach { record =>
          println(Console.GREEN + s"      Key: ${record._1} | median record: ${record._2.mkString(",")}" + Console.RESET)
        }

      case "globalmedian" =>
        // ONE row for the whole dataset: the pair at the midpoint of the key-ordered data.
        println(Console.CYAN + "      [Global Median] the midpoint pair of the whole dataset:" + Console.RESET)
        sampleData.foreach { record =>
          println(Console.GREEN + s"      Key: ${record._1} | median record: ${record._2.mkString(",")}" + Console.RESET)
        }

      case "invertedindex" =>
        // The FLAT stream of <Word, DocID> pairs, grouped by word. A word's postings are one
        // contiguous run; the master cuts the stream where the word changes (SaveResult).
        val pureInvertedData = sampleData.filter(_._1 != Int.MaxValue)
        println(Console.CYAN + "      [Per-Key Inverted Index] <Word, DocID> stream, grouped by word:" + Console.RESET)
        pureInvertedData.foreach { record =>
          println(s"      Word: ${record._1} | DocID: ${if (record._2.length > 0) record._2(0) else "ERR"}")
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
