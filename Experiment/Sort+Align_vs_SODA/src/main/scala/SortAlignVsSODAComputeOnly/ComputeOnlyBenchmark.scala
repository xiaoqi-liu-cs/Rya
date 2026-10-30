package SortAlignVsSODAComputeOnly

import java.io.{BufferedReader, File, FileReader, FileWriter}
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

import SODACommon.Phases

// =================================================================================================
// COMPUTATION ONLY: Sort+Align vs SODA on ONE node, without Spark. Its own jar
// (SortAlignVsSODAComputeOnly.jar), run by run_SortAlign_vs_SODA_ComputeOnly.sh /
// TEST_SortAlign_vs_SODA_ComputeOnly.sh.
//
// The algorithm files of this package are VERBATIM copies of the Spark harness's
// (src/main/scala/SortAlignVsSODASpark, package SortAlignVsSODASpark); only the package line differs, and
// Methods.scala / SODAProtocol/SODAVersion.scala hold only the objects Methods and SODAVersion (the rest
// of those files needs Spark). The run scripts check this before every build, so the computation
// measured here is the computation of the Spark harness.
//
// Structure of Experiment/Microbenchmark_OHIST (BenchmarkOHIST): one JVM, one thread, no Spark; all the
// keys of the input file are the key list of one node; every method gets its own fresh copy of the same
// keys (copied before the timer); the timer covers the method only (no file I/O); with REPETITIONS >= 2
// the first repetition is a warm-up and the median run by TOTAL is taken over the others.
//
// One run computes the dense histogram H[0..k) of the n keys (k = number of distinct keys, every key in
// [0, k), as Rya's OHIST assumes):
//   Sort+Align  SortAlign.runSortAlign: the copy of Rya_Jobs' SortAlign that the Spark harness runs on
//               every node (OSORT, count scan, OCOMPACT, ReverseOCompact into the k slots).
//   SODA-*      SODA's oblivious aggregate with N = 1 node, the same functions the Spark harness runs:
//               stage 1 (SODAStage1: Alg. 3 + Alg. 1 BuildBuckets), the node's one bucket as its received
//               input (N = 1: no exchange), stage 2 (SODAStage2: OMerge of the one bucket, aggregation
//               scan, OLocalFilter), then the dense H from R (SODAGlobalHistogram.assemble, as the
//               Spark harness's driver).
// Both methods end with the same object (H, k counts), so the totals are comparable. Same OSort for
// every method (OSORT_IMPL). Absent here: Spark, the layout of the keys over W nodes, the exchange and
// treeAggregate (the communication, measured by the Spark harness).
//
// Order: for every file and every OSORT_IMPL, repetition by repetition, every method in turn (the
// methods are interleaved, so drift of the machine does not favour the method that runs first).
// Output: console, and ./result_plot/result_compute_only.csv (one row per run plus the median row).
// =================================================================================================
object ComputeOnlyBenchmark {

  // Reads a system property, treating an EMPTY value as ABSENT (as the harness's CompareConfig.prop).
  def prop(key: String, default: String): String = {
    val v = sys.props.getOrElse(key, default)
    if (v == null || v.trim.isEmpty) default else v
  }

  // Step slots: Sort+Align uses Methods.SA_*; SODA uses SODAVersion.A3_OSORT .. A2_OLOCALFILTER plus
  // DENSE_H (H from R, the work of the Spark harness's driver).
  private val DENSE_H: Int = SODAVersion.NUM_STEPS
  private val SODA_STEP_NAMES: Array[String] = SODAVersion.STEP_NAMES :+ "DENSE-H"
  private val SA_STEP_NAMES: Array[String] = Array.tabulate(Methods.NUM_STEPS)(i => s"SA-$i")
  private val SODA_CODE_SEED = 1000L   // the Spark harness's seed of partition 0 (1000L + partition index)

  // The rows of one method (the Spark harness's row names; stage 3 has no counterpart on one node).
  def rows(m: String): Seq[(String, Seq[Int])] =
    if (m == Methods.SORT_ALIGN) Methods.rows(m).filter(_.stage == 1).map(r => (r.name, r.steps))
    else Methods.rows(m).filter(_.stage <= 2).map(r => (r.name, r.steps)) :+ (("DENSE-H", Seq(DENSE_H)))

  // Every row name of every method, in CSV column order.
  val ALL_ROWS: Seq[String] = Methods.ALL.flatMap(m => rows(m).map(_._1)).distinct

  final case class Run(method: String, osortImpl: String, repStr: String, totalSec: Double, rowSec: Seq[(String, Double)])

  // What a SODA run produced besides H: its N = 1 stage-1 buckets, its own output R, and how to read a
  // bucket slot. Filled after the timer, only when CHECK_CORRECTNESS is on.
  final class Intermediates {
    var buckets: Array[Array[Long]] = null
    var R: Array[Long] = null
    var decode: Long => Long = null
  }

  // -----------------------------------------------------------------------------------------------
  // One timed run. `keys` is a fresh copy owned by this run (SODA sorts it in place).
  // Returns (H, the step nanoseconds, the total nanoseconds). `keep` (checks only) receives the SODA
  // intermediates after the timer has stopped.
  // -----------------------------------------------------------------------------------------------
  def runMethod(method: String, keys: Array[Int], k: Int, keep: Intermediates = null): (Array[Int], Array[Long], Long) = {
    if (method == Methods.SORT_ALIGN) {
      val ph = new Phases(SA_STEP_NAMES)
      val t0 = System.nanoTime()
      ph.start()
      val H = SortAlign.runSortAlign(keys, k, ph)
      val total = System.nanoTime() - t0
      (H, ph.nanos, total)
    } else {
      val code = method == Methods.SODA_CODE
      val n = keys.length
      val N = 1
      val ph = new Phases(SODA_STEP_NAMES)
      val t0 = System.nanoTime()
      ph.start()
      val pk = SODAStage1.packer(N, k, n)
      // Stage 1 on the node: its N = 1 buckets.
      val buckets =
        if (code) SODAStage1.codeStage1(keys, N, pk, ph, SODA_CODE_SEED)
        else SODAStage1.paperStage1(keys, N, pk, ph)
      // N = 1: the node receives its own (single) bucket; stage 2 on that input.
      val R =
        if (code) SODAStage2.codeStage2(buckets, k, pk, ph, n)
        else SODAStage2.paperStage2(buckets, k, ph, n)
      val H = SODAGlobalHistogram.assemble(Array(R), k)
      ph.stop(DENSE_H)
      val total = System.nanoTime() - t0
      if (keep != null) {                     // after the timer, for the correctness checks only
        keep.buckets = buckets
        keep.R = R
        keep.decode = if (code) (x: Long) => pk.pkvRec(x) else (x: Long) => x
      }
      (H, ph.nanos, total)
    }
  }

  // -----------------------------------------------------------------------------------------------
  // CHECK_CORRECTNESS, after the timer. One node (N = 1), so its partition is the whole input `input`:
  //   Sort+Align  H is the histogram of the input (on one node its local histogram is the global one).
  //   SODA-*      stage 1 (HIST_END=local of the Spark harness): the node's bucket holds the local
  //               aggregate (SODACheckCorrectness.checkStage1, checkStage1PerSender);
  //               SODA's own output R: every key once, with its count (checkSODAOutput);
  //               H is the histogram of the input (checkGlobal).
  // The same check functions as the Spark harness (SODACheckCorrectness.scala is a verbatim copy).
  // -----------------------------------------------------------------------------------------------
  def checkRun(method: String, h: Array[Int], keep: Intermediates, input: Array[Int], k: Int): Boolean = {
    var ok = true
    if (method != Methods.SORT_ALIGN) {
      val tagged = keep.buckets.zipWithIndex.map { case (b, j) => (0, j, b) }
      ok &= SODACheckCorrectness.checkStage1(tagged, keep.decode, input, k, 1)
      ok &= SODACheckCorrectness.checkStage1PerSender(tagged, keep.decode, input, k, 1)
      ok &= SODACheckCorrectness.checkSODAOutput(Array((0, keep.R)), input, k, 1)
    }
    if (h.length != k) {
      println(Console.RED + s"      [X] H holds ${h.length} counts, expected k = $k." + Console.RESET)
      ok = false
    } else ok &= SODACheckCorrectness.checkGlobal(input, h)
    ok
  }

  // -----------------------------------------------------------------------------------------------
  // Input: the key column of a CSV (header in the first line), as Ints. Not timed.
  // -----------------------------------------------------------------------------------------------
  def loadKeys(path: String, keyColumn: String): Array[Int] = {
    val br = new BufferedReader(new FileReader(path), 1 << 20)
    try {
      val header = br.readLine().split(",").map(_.trim)
      val col = header.indexOf(keyColumn)
      require(col >= 0, s"key column '$keyColumn' not found in $path (header: ${header.mkString(",")})")
      val out = new scala.collection.mutable.ArrayBuilder.ofInt
      var line = br.readLine()
      while (line != null) {
        if (line.trim.nonEmpty) {
          var start = 0
          var f = 0
          while (f < col) { start = line.indexOf(',', start) + 1; f += 1 }
          var end = line.indexOf(',', start)
          if (end < 0) end = line.length
          out += line.substring(start, end).trim.toInt
        }
        line = br.readLine()
      }
      out.result()
    } finally br.close()
  }

  // Plain counts of the input (client side, for k and for the correctness check).
  def plainCounts(keys: Array[Int]): Array[Int] = {
    var mx = -1
    var i = 0
    while (i < keys.length) { require(keys(i) >= 0, s"negative key ${keys(i)}"); if (keys(i) > mx) mx = keys(i); i += 1 }
    val c = new Array[Int](mx + 1)
    i = 0
    while (i < keys.length) { c(keys(i)) += 1; i += 1 }
    c
  }

  // -----------------------------------------------------------------------------------------------
  // JIT warm-up of every method's code path for every OSORT_IMPL (as SortAlignVsSODAJobs.runJITWarmup,
  // with N = 1): 16384 keys, k = 512 and k = 16384, twice.
  // -----------------------------------------------------------------------------------------------
  def runJITWarmup(methods: Seq[String], osortImpls: Seq[String]): Unit = {
    println(Console.YELLOW + s"\n=== Starting JIT Compiler Warmup (${methods.mkString(", ")}; OSORT_IMPL ${osortImpls.mkString(", ")}) ===" + Console.RESET)
    val warmupSize = 16384
    for (impl <- osortImpls; _ <- 1 to 2; kWarm <- Seq(512, warmupSize); method <- methods) {
      sys.props.put("OSORT_IMPL", impl)
      val rand = new scala.util.Random(42)
      val warmupKeys = Array.tabulate(warmupSize)(i => if (i < kWarm) i else rand.nextInt(kWarm))
      for (i <- warmupSize - 1 to 1 by -1) {
        val j = rand.nextInt(i + 1)
        val t = warmupKeys(i); warmupKeys(i) = warmupKeys(j); warmupKeys(j) = t
      }
      runMethod(method, warmupKeys, kWarm)
    }
    forceGcAndCooldown(1000)
    println(Console.YELLOW + "=== JIT Warmup Complete ===" + Console.RESET)
  }

  def forceGcAndCooldown(waitTimeMs: Long): Unit = {
    val runtime = Runtime.getRuntime
    val before = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024 * 1024)
    System.gc()
    System.runFinalization()
    System.gc()
    Thread.sleep(waitTimeMs)
    val after = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024 * 1024)
    println(s"          [JVM] GC: ${before}GB -> ${after}GB.")
  }

  private def csvFile: File = {
    val dir = new File("./result_plot")
    if (!dir.exists()) dir.mkdirs()
    new File(dir, "result_compute_only.csv")
  }

  // ./result_plot/result_compute_only.csv: Method,OSORT_IMPL,InputFile,NumRecords,NumKeys,Repetition,TOTAL(s),
  // then one column per row name (ALL_ROWS); a row that a method does not have is left empty.
  def saveCsv(fileName: String, n: Int, k: Int, r: Run): Unit = {
    val f = csvFile
    val needsHeader = !f.exists()
    val fw = new FileWriter(f, true)
    try {
      if (needsHeader)
        fw.write("Method,OSORT_IMPL,InputFile,NumRecords,NumKeys,Repetition,TOTAL(s)," + ALL_ROWS.map(x => s"$x(s)").mkString(",") + "\n")
      val m = r.rowSec.toMap
      fw.write(Seq(r.method, r.osortImpl, fileName, n.toString, k.toString, r.repStr, r.totalSec.toString).mkString(",") + "," +
               ALL_ROWS.map(x => m.get(x).map(_.toString).getOrElse("")).mkString(",") + "\n")
    } finally fw.close()
  }

  def printRun(r: Run, tag: String): Unit = {
    println(f"       $tag%-26s ${r.method}%-11s [${r.osortImpl}%-9s] TOTAL ${r.totalSec}%9.3f s   " +
            r.rowSec.map { case (name, s) => f"$name $s%.3f" }.mkString(" | "))
  }

  def main(args: Array[String]): Unit = {
    val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    println(Console.GREEN + s"\n>>> SORT+ALIGN-VS-SODA (COMPUTATION ONLY, one node, no Spark) Started at: ${LocalDateTime.now().format(fmt)}" + Console.RESET)

    val inputDir = sys.props.getOrElse("INPUT_DIRECTORY", "")
    val inputFiles = sys.props.getOrElse("INPUT_FILES", "").split(",").map(_.trim).filter(_.nonEmpty)
    val keyColumns = sys.props.getOrElse("KEY_COLUMN_NAMES", "column0").split(",").map(_.trim)
    require(inputFiles.length == keyColumns.length, "INPUT_FILES and KEY_COLUMN_NAMES differ in length")
    val methods = prop("METHODS", Methods.ALL.mkString(",")).split(",").map(_.trim).filter(_.nonEmpty).map(Methods.parse).toSeq
    val osortImpls = prop("OSORT_IMPLS", "padded").split(",").map(_.trim.toLowerCase).filter(_.nonEmpty).toSeq
    osortImpls.foreach(i => require(i == "padded" || i == "recursive", s"OSORT_IMPLS: 'padded' or 'recursive', got '$i'"))
    val repetitions = prop("REPETITIONS", "4").toInt
    val sleepingTime = prop("SLEEPING_TIME", "1000").toLong
    val checkCorrectness = prop("CHECK_CORRECTNESS", "false").toBoolean
    val warmupReps = if (repetitions >= 2) 1 else 0
    val measuredReps = repetitions - warmupReps

    println(f"[Config] INPUT_DIRECTORY   : $inputDir")
    println(f"[Config] INPUT_FILES       : ${inputFiles.mkString(", ")}")
    println(f"[Config] METHODS           : ${methods.mkString(", ")}   (SODA with N = 1 node)")
    println(f"[Config] OSORT_IMPLS       : ${osortImpls.mkString(", ")}")
    println(f"[Config] BITONIC_BLOCK_KB  : ${sys.props.getOrElse("BITONIC_BLOCK_KB", "64")}")
    println(f"[Config] OCOMPACT_ALGO     : ${sys.props.getOrElse("OCOMPACT_ALGO", "orcompact")}   (Sort+Align)")
    println(f"[Config] REPETITIONS       : $repetitions   ($warmupReps warm-up + $measuredReps measured, median by TOTAL)")
    println(f"[Config] CHECK_CORRECTNESS : $checkCorrectness")

    runJITWarmup(methods, osortImpls)

    for (fi <- inputFiles.indices) {
      val path = new File(inputDir, inputFiles(fi)).getAbsolutePath
      val fileName = inputFiles(fi)
      println(Console.MAGENTA + s"\n\n==================================================================================")
      println(s"   FILE = $fileName")
      println("==================================================================================" + Console.RESET)
      var input = loadKeys(path, keyColumns(fi))
      var counts = plainCounts(input)
      val n = input.length
      val k = counts.count(_ > 0)
      // Keys in [0, k), k = the number of distinct keys (public metadata; as the Spark harness checks).
      require(counts.length == k, s"keys must be in [0, $k), found key ${counts.length - 1}")
      println(f"     [Info] n = $n%,d records, k = $k%,d distinct keys")
      if (!checkCorrectness) counts = null
      forceGcAndCooldown(sleepingTime)

      for (impl <- osortImpls) {
        sys.props.put("OSORT_IMPL", impl)
        val measured = scala.collection.mutable.LinkedHashMap[String, scala.collection.mutable.ArrayBuffer[Run]]()
        methods.foreach(m => measured(m) = scala.collection.mutable.ArrayBuffer[Run]())
        for (rep <- 1 to repetitions) {
          val isWarmup = rep <= warmupReps
          val repStr = if (isWarmup) s"$rep(warmup)" else rep.toString
          println(Console.CYAN + s"\n    --- OSORT_IMPL = $impl, repetition $rep / $repetitions${if (isWarmup) "  [WARM-UP, excluded from the median]" else ""} ---" + Console.RESET)
          for (method <- methods) {
            var keys = input.clone()                              // fresh copy, before the timer
            val keep = if (checkCorrectness) new Intermediates else null
            val (h, nanos, total) = runMethod(method, keys, k, keep)
            keys = null
            val r = Run(method, impl, repStr, total / 1e9, rows(method).map { case (name, steps) => (name, steps.map(nanos(_)).sum / 1e9) })
            printRun(r, s"rep $repStr")
            if (checkCorrectness) {
              val ok = checkRun(method, h, keep, input, k)
              val what = s"$method, OSORT_IMPL=$impl, $fileName, repetition $repStr"
              println(if (ok) Console.GREEN + s"         [CheckCorrectness] PASSED: $what" + Console.RESET
                      else Console.RED + s"         [CheckCorrectness] FAILED: $what" + Console.RESET)
              require(ok, s"CheckCorrectness FAILED: $what")
            }
            saveCsv(fileName, n, k, r)
            if (!isWarmup) measured(method) += r
            forceGcAndCooldown(sleepingTime)
          }
        }
        println(Console.GREEN + s"\n    === Median of $measuredReps measured run(s): $fileName, OSORT_IMPL = $impl ===" + Console.RESET)
        for ((method, rs) <- measured if rs.nonEmpty) {
          val med = rs.sortBy(_.totalSec).apply((rs.length - 1) / 2)
          printRun(med, "MEDIAN")
          saveCsv(fileName, n, k, med.copy(repStr = "Median"))
        }
      }
      input = null
      counts = null
      forceGcAndCooldown(sleepingTime)
    }
    println(Console.GREEN + s"\n>>> FINISHED at ${LocalDateTime.now().format(fmt)}. Results: ${csvFile.getPath}" + Console.RESET)
  }
}
