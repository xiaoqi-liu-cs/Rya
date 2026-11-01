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
 *   cpu - non-pull elapsed wall time: total - in - out. In SGX it can include runtime stalls.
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
  //   CPU        : non-pull elapsed wall time = TOTAL - shuffle-in - build-out. Check TOTAL and
  //                input alongside it before interpreting a worker spread as algorithm work.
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

  // ===============================================================================================
  // [1b] PER-WORKER breakdown. The block above divides every column by the worker count, which is
  // exactly what hides a timing side channel: a phase that is fast on the worker holding a hot key
  // and slow on the others averages to the same number as a phase that is uniform. This block shows
  // the columns WITHOUT that division, one row per worker, and ends each phase with
  //
  //     spread = max(worker CPU) / min(worker CPU)
  //
  // 1.00x means every worker spent the same CPU, i.e. no timing signal. A spread well above 1
  // means the work a worker did depended on the data it received.
  //
  // The DRIVER row is the work the master did on its own (some reducer jobs assemble their result
  // there). It is not a worker, so it is excluded from the spread.
  // ===============================================================================================
  // A spread this small is not a signal. Measured on a column that is data-INDEPENDENT by
  // construction (shuffle-in, over equally padded volume, same code on both workers), two workers
  // differed by 1.29x within a single repetition. So red is reserved for a spread that clears that
  // noise floor, and the band in between is only worth a second look.
  private final val SPREAD_WARN: Double = 1.20
  private final val SPREAD_BAD: Double = 1.30

  def printPerWorkerMetrics(repStr: String, phases: Seq[PhaseTimePerWorker],
                            reducer: PhaseTimePerWorker, numWorkers: Int,
                            realsPerWorker: Array[Int] = null): Unit = {
    println("")
    println(Console.CYAN + RULE_EQ + Console.RESET)
    println(Console.CYAN + f"   [1b] PER-WORKER ALGORITHM TIME   (repetition $repStr)" + Console.RESET)
    println(Console.CYAN + RULE_EQ + Console.RESET)
    // How many REAL records the balanced allocation gave each worker. Without this line the reducer
    // CPU column is unreadable: a reducer that owns no real records has almost nothing to do, and
    // the resulting spread says more about the allocation than about the data.
    if (realsPerWorker != null && realsPerWorker.nonEmpty) {
      val tot = realsPerWorker.map(_.toLong).sum
      val cells = realsPerWorker.zipWithIndex.map { case (c, w) =>
        val pct = if (tot > 0L) 100.0 * c / tot else 0.0
        f"w$w = $c%,d ($pct%.1f%%)"
      }
      println("    REAL RECORDS OWNED:  " + cells.mkString("   "))
      if (realsPerWorker.count(_ > 0) == 1 && numWorkers > 1) {
        println(Console.RED + "    [!] ONE worker owns every real record. Next-Fit fills reducer 0 to " +
                "nr_global = ceil(ALPHA * N / r) before it moves on, and with ALPHA >= r that capacity " +
                "is the whole dataset, so the reducer CPU spread below measures the ALLOCATION, not the " +
                "key distribution. Lower ALPHA or raise the worker count." + Console.RESET)
      }
    }
    println(f"    ${"PHASE/WORKER"}%-12s ${"shuffle-in"}%12s ${"CPU"}%12s ${"build-out"}%12s ${"TOTAL"}%12s")

    for (p <- phases :+ reducer) {
      println("    " + "-" * (RULE_W - 4))
      var w = 0
      while (w < numWorkers) {
        phaseRow(s"${p.name}/w$w", p.in(w), p.cpu(w), p.out(w), p.total(w))
        w += 1
      }
      val d = p.numSlots - 1
      // Only shown when the driver actually did something, so shuffle-only runs stay compact.
      if (p.total(d) != 0.0) phaseRow(s"${p.name}/driver", p.in(d), p.cpu(d), p.out(d), p.total(d))
      val spread = p.cpuSpread
      // max-min is reported next to max/min on purpose: when the smaller worker is near zero the
      // ratio explodes on a noisy baseline, and the absolute gap is the honest number to read.
      val cpuW = p.cpu.dropRight(1)
      val gap = if (cpuW.isEmpty) 0.0 else cpuW.max - cpuW.min
      val line = f"    ${p.name}%-12s CPU spread (max/min over workers) = $spread%.3fx" +
                 f"   (max-min = $gap%.4f s; TOTAL spread = ${p.totalSpread}%.3fx)"
      println(if (spread >= SPREAD_BAD) Console.RED + line + Console.RESET
              else if (spread >= SPREAD_WARN) Console.YELLOW + line + Console.RESET
              else Console.GREEN + line + Console.RESET)
      if (spread >= SPREAD_WARN && p.totalSpread <= 1.10 && p.inSpread >= SPREAD_WARN) {
        println(Console.YELLOW + "    [Timing] Similar phase TOTALs but different iterator-pull/compute-wall splits. " +
                "This CPU spread alone does not establish different algorithm work; inspect [1d]." + Console.RESET)
      }
    }
    println(Console.CYAN + RULE_EQ + Console.RESET)
  }

  /** Checkpoints inside the existing elapsed CPU column; none is an SGX thread-CPU clock. */
  def printPerWorkerSubphases(repStr: String, oalloc: PhaseTimePerWorker,
                             reducer: PhaseTimePerWorker, metrics: RyaMetrics,
                             numWorkers: Int): Unit = {
    println(s"\n[1d] PER-WORKER NON-PULL WALL SUBPHASES (repetition $repStr; seconds)")
    println("    PHASE/WORKER       BUILD/PACK       SORT       SPLIT/SCAN       OTHER")
    val rows = Seq(
      (oalloc, metrics.oallocBuildNonPullPw.seconds, metrics.oallocSortPw.seconds,
       metrics.oallocSplitPw.seconds),
      (reducer, metrics.reducerPackNonPullPw.seconds, metrics.reducerSortPw.seconds,
       metrics.reducerScanCompactPw.seconds))
    for ((phase, build, sort, tail) <- rows; w <- 0 until numWorkers) {
      val other = phase.cpu(w) - build(w) - sort(w) - tail(w)
      println(f"    ${phase.name + "/w" + w}%-17s ${build(w)}%10.4f s ${sort(w)}%10.4f s " +
              f"${tail(w)}%10.4f s ${other}%10.4f s")
    }
    println("    BUILD/PACK excludes iterator pulls. OTHER includes work between checkpoints and bookkeeping.")
    println("    OALLOC: BUILD/PACK = Next-Fit, the quotas, reading the reals and the dummies keyed by LastKey; SORT = OSORT")
    println("    of the reals and the dummies; SPLIT/SCAN = the partition by key range into the r partitions.")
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
    println(f"    -  Summed Spark Task GC    : $totalGCTime%.4f s")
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
    println(f"    -  Summed Spark Task GC    : $medianGCTime%.4f s")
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
