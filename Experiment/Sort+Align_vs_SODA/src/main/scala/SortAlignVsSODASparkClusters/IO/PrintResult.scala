package SortAlignVsSODASparkClusters

/**
 * One row of the [1] table, measured as three DISJOINT parts (Rya_Jobs' PhaseTime, unchanged):
 *   in  - pulling records out of the Spark iterator (cache or shuffle reader)
 *   cpu - the algorithm itself
 *   out - building the tuples the next shuffle writer consumes
 */
case class PhaseTime(name: String, in: Double, cpu: Double, out: Double) {
  def total: Double = in + cpu + out
}

// Spark's own counters for one run (HardwareListener, ResultSizeListener), summed over all workers.
case class HwTimes(gc: Double, readMB: Double, writeMB: Double, fetchWait: Double, writeTime: Double,
                   memSpillMB: Double, diskSpillMB: Double, serTime: Double, resultMB: Double)

/**
 * Result of one run.
 *   rows          the method's rows (Methods.rows), mean per node; stage 3 includes the driver's time
 *   stage         the stage of every row (1 local, 2 SODA stage 2, 3 global combine)
 *   cpuMax        CPU of the slowest node per stage (stage 1, stage 2, stage 3's tasks) + the driver
 *   nativeSec     SODA, HIST_END=global: wall clock until every node holds R_j (0 otherwise)
 *   totalSec      wall clock of the run (the timer)
 */
case class RunResult(method: String, histEnd: String, osortImpl: String, numWorkers: Int, numSenders: Int,
                     numKeys: Int, numRecords: Int, rows: Seq[PhaseTime], stage: Seq[Int],
                     cpuMax: Seq[Double], driverSec: Double, nativeSec: Double, totalSec: Double,
                     exchangeRecords: Long, outputRecords: Long, hw: HwTimes) {
  def cpuTotal: Double = rows.map(_.cpu).sum
  def stageSum(s: Int, f: PhaseTime => Double): Double = rows.zip(stage).filter(_._2 == s).map(r => f(r._1)).sum
  def commSpark: Double = totalSec - cpuTotal                // E2E minus the CPU computation (mean per node)
  def criticalCpu: Double = cpuMax.sum + driverSec           // slowest node per stage, plus the driver
}

object PrintResult {
  private final val RULE_W: Int = 68
  private final val RULE_EQ: String = "=" * RULE_W
  private final val RULE_DASH: String = "-" * RULE_W

  private def phaseRow(label: String, in: Double, cpu: Double, out: Double, total: Double,
                       highlight: Boolean = false): Unit = {
    val line = f"    $label%-13s ${in}%10.4f s ${cpu}%10.4f s ${out}%10.4f s ${total}%10.4f s"
    println(if (highlight) Console.YELLOW + line + Console.RESET else line)
  }

  private def printBody(r: RunResult): Unit = {
    println(Console.YELLOW + s"[1] ALGORITHM TIME (Parallel Average per Node): ${r.method}, HIST_END=${r.histEnd}, OSORT_IMPL=${r.osortImpl}" + Console.RESET)
    println(f"    ${"ROW"}%-13s ${"shuffle-in"}%12s ${"CPU"}%12s ${"build-out"}%12s ${"TOTAL"}%12s")
    println("    " + "-" * (RULE_W - 4))
    var prevStage = -1
    for ((p, s) <- r.rows.zip(r.stage)) {
      if (prevStage != -1 && s != prevStage) println("    " + "." * (RULE_W - 4))
      phaseRow(p.name, p.in, p.cpu, p.out, p.total)
      prevStage = s
    }
    println("    " + "=" * (RULE_W - 4))
    phaseRow(Methods.CPU_TOTAL, r.rows.map(_.in).sum, r.cpuTotal, r.rows.map(_.out).sum, r.rows.map(_.total).sum, highlight = true)
    println(RULE_DASH)
    println(Console.GREEN + "[2] END-TO-END TIME" + Console.RESET)
    println(Console.GREEN + f"    => TOTAL WALL CLOCK        : ${r.totalSec}%.4f s" + Console.RESET)
    println(f"    -  CPU-TOTAL (mean per node): ${r.cpuTotal}%.4f s   (local ${r.stageSum(1, _.cpu)}%.4f, stage 2 ${r.stageSum(2, _.cpu)}%.4f, global ${r.stageSum(3, _.cpu)}%.4f)")
    println(Console.GREEN + f"    -  E2E - CPU-TOTAL          : ${r.commSpark}%.4f s   (communication + Spark)" + Console.RESET)
    println(f"    -  CPU, slowest node        : ${r.criticalCpu}%.4f s   (local ${r.cpuMax(0)}%.4f, stage 2 ${r.cpuMax(1)}%.4f, global tasks ${r.cpuMax(2)}%.4f, driver ${r.driverSec}%.4f)")
    if (r.nativeSec > 0)
      println(f"    -  SODA's own end           : ${r.nativeSec}%.4f s   (every node holds its R_j)")
    println(RULE_DASH)
    println(Console.CYAN + "[3] NETWORK & I/O OVERHEAD (Sum across all Workers)" + Console.RESET)
    println(f"    -  Network Shuffle Read    : ${r.hw.readMB}%.2f MB")
    println(f"    -  Network Shuffle Write   : ${r.hw.writeMB}%.2f MB")
    println(f"    -  Task results to driver  : ${r.hw.resultMB}%.2f MB")
    println(f"    -  Shuffle Read Wait Time  : ${r.hw.fetchWait}%.4f s")
    println(f"    -  Shuffle Disk Write Time : ${r.hw.writeTime}%.4f s")
    println(RULE_DASH)
    println(Console.MAGENTA + "[4] JVM PRESSURE & SERIALIZATION (Sum across all Workers)" + Console.RESET)
    println(f"    -  Total JVM GC Time       : ${r.hw.gc}%.4f s")
    println(f"    -  RPC Serialization Time  : ${r.hw.serTime}%.4f s")
    if (r.hw.memSpillMB > 0 || r.hw.diskSpillMB > 0) {
      println(Console.RED + f"    -  [!] Memory Spilled      : ${r.hw.memSpillMB}%.2f MB")
      println(f"    -  [!] Disk Spilled        : ${r.hw.diskSpillMB}%.2f MB" + Console.RESET)
    } else {
      println(f"    -  Memory/Disk Spill       : 0.00 MB (Perfect memory fit)")
    }
  }

  // Block [6]: what every row is, and the method's own sizes.
  private def printMethod(r: RunResult): Unit = {
    val code = r.method == Methods.SODA_CODE
    println(RULE_DASH)
    println(Console.CYAN + s"[6] ${r.method} (W = ${r.numWorkers} nodes, ${r.numSenders} partitions, n = ${r.numRecords}, k = ${r.numKeys})" + Console.RESET)
    for (row <- Methods.rows(r.method)) {
      val what = if (code && row.code.nonEmpty) s"${row.what}  [${row.code}]" else row.what
      println(f"         ${row.name}%-13s = $what%s")
    }
    if (r.method != Methods.SORT_ALIGN) {
      println(f"    -  SODA buckets ${if (r.histEnd == "local") "built (not sent)" else "exchanged"}%-17s : ${r.exchangeRecords}%,d records (${r.exchangeRecords * 8.0 / 1024 / 1024}%.2f MB)")
      if (r.histEnd == "global")
        println(f"    -  SODA output, sum of |R_j| = cnt     : ${r.outputRecords}%,d records")
    }
    println(RULE_EQ + "\n")
  }

  // `repStr` rather than an Int so the warm-up repetition can be shown as "1(warmup)", as in Rya_Jobs.
  def printMetrics(repStr: String, r: RunResult): Unit = {
    println("\n" + RULE_EQ)
    println(f"   PERFORMANCE METRICS (REP $repStr) ")
    println(RULE_EQ)
    printBody(r)
    printMethod(r)
  }

  def printMedianMetrics(measuredReps: Int, r: RunResult): Unit = {
    println("\n" + RULE_EQ)
    println(f"   MEDIAN PERFORMANCE METRICS over $measuredReps measured repetition(s)")
    println(RULE_EQ)
    printBody(r)
    printMethod(r)
  }
}
