// =================================================================================================
// One driver for all four arms.
//
// The four arms used to be four projects, each with its own main and its own driver process. On the
// cluster in sgx mode every driver process is a 128G enclave that takes about 7 minutes to build, so
// running five experiments meant building five driver enclaves. This entry point runs them all in
// ONE driver JVM, hence in ONE enclave: the arms still create and stop their own SparkContext per
// repetition exactly as before, so the executor enclaves come and go exactly as before.
//
// EXPERIMENTS selects which arms run, and in which order:
//
//     -DEXPERIMENTS="Rya,Weave,Opaque-IntraSort,Opaque-OsortWhole,NativeSpark"
//
// Everything else (INPUT_FILES, KEY_COLUMN_NAMES, REDUCER_JOBS, NUM_WORKERS, REPETITIONS, ...) is
// read by the arms themselves, unchanged, so one group's configuration applies to every arm in it.
//
// Before calling each arm, this driver sets RESULT_CSV_PATH to result_plot/<arm>.csv. Each arm's
// SaveResult class reads that property when writing timing metrics. It also changes
// OPAQUE_LOCAL_SORT on the driver and in the executor JVM options before each Opaque SparkContext.
// =================================================================================================
object Main {

  // The experiment names EXPERIMENTS accepts, in canonical spelling. Matching ignores case, spaces,
  // '-' and '_', so "opaque intrasort" and "Opaque_IntraSort" both work.
  private val Rya = "Rya"
  private val Weave = "Weave"
  private val OpaqueIntra = "Opaque-IntraSort"
  private val OpaqueOsort = "Opaque-OsortWhole"
  private val NativeSpark = "NativeSpark"

  private val Known = Seq(Rya, Weave, OpaqueIntra, OpaqueOsort, NativeSpark)

  /** "Opaque_IntraSort" -> "opaqueintrasort", so a name survives any spelling of the separators. */
  private def norm(s: String): String =
    s.trim.toLowerCase.filter(c => c.isLetterOrDigit)

  private val byName: Map[String, String] = Known.map(n => norm(n) -> n).toMap ++ Map(
    // Spellings that appeared in earlier scripts.
    norm("Opaque-Quicksort") -> OpaqueIntra,
    norm("Opaque-OSORT") -> OpaqueOsort,
    norm("Native") -> NativeSpark,
    norm("Native-Spark") -> NativeSpark)

  // -----------------------------------------------------------------------------------------------
  // Which reducer jobs an arm can run.
  //
  // Opaque has no per-key non-associative reduce: its oblivious aggregation (Sec. 5.2.2) propagates
  // only a FIXED-SIZE partial aggregate across partitions, and column sort (Sec. 5.1.2) may split one
  // key across partitions. Global Median is NOT such a reduce - it asks for a PUBLIC RANK of the
  // already globally sorted output - so Opaque runs it.
  //
  // A job an arm cannot run is dropped from that arm's REDUCER_JOBS with a note, before the arm
  // starts. Dropping it here rather than letting the arm throw keeps one unsupported entry in a
  // group from ending the whole group and losing the other arms' results.
  // -----------------------------------------------------------------------------------------------
  private val UnsupportedJobs: Map[String, Set[String]] = Map(
    OpaqueIntra -> Set("median", "perkeymedian", "invertedindex"),
    OpaqueOsort -> Set("median", "perkeymedian", "invertedindex"))

  // "histogram-k=n" is the histogram job of the SAMPLING option (k unknown, k = n), which only Rya
  // and Weave implement; the other arms would otherwise run it as an unknown job (shuffle only) and
  // record a row under that name. It is dropped from their REDUCER_JOBS the same way.
  // "samplinghistogram", its earlier name, is still accepted and renamed (Rya's and Weave's canonicalJob).
  private val HistogramKn = _root_.Rya.RyaConfig.HISTOGRAM_K_N
  private def canonicalJob(job: String): String = _root_.Rya.RyaConfig.canonicalJob(job)
  private val SamplingOnlyJobs: Set[String] = Set(HistogramKn)
  private val SamplingArms: Set[String] = Set(Rya, Weave)

  private val KnownJobs = Set("", "none", "histogram", "globalsort", "globalmedian", "median",
                              "perkeymedian", "invertedindex", "pagerank", HistogramKn)

  private def restoreProperty(key: String, value: Option[String]): Unit = value match {
    case Some(v) => sys.props.put(key, v)
    case None => sys.props.remove(key)
  }

  private def runArm(name: String, jobs: String, executorOptions: Option[String]): Unit = {
    // The arms read REDUCER_JOBS themselves; give each one only the jobs it can run.
    sys.props.put("REDUCER_JOBS", jobs)
    // SaveResult writes on the driver. Select a real CSV file for each run, including
    // Opaque's two sort modes, without requiring filesystem links inside Gramine.
    val resultDir = new java.io.File("./result_plot")
    require(resultDir.isDirectory || resultDir.mkdirs(), s"Cannot create ${resultDir.getPath}")
    sys.props.put("RESULT_CSV_PATH", s"./result_plot/$name.csv")

    // SparkConf(loadDefaults=true) reads spark.* system properties for every new SparkContext.
    // The shell supplies the shared executor options as a driver property so we can append the
    // active Opaque sort mode for each fresh executor JVM. Its own startup check verifies equality.
    executorOptions.foreach(v => sys.props.put("spark.executor.extraJavaOptions", v))

    name match {
      case Rya =>
        Rya_run()
      case Weave =>
        Weave_run()
      case OpaqueIntra =>
        sys.props.put("OPAQUE_LOCAL_SORT", "IntraSort")
        executorOptions.foreach(v => sys.props.put("spark.executor.extraJavaOptions", v + " -DOPAQUE_LOCAL_SORT=IntraSort"))
        Opaque_run()
      case OpaqueOsort =>
        sys.props.put("OPAQUE_LOCAL_SORT", "OsortWhole")
        executorOptions.foreach(v => sys.props.put("spark.executor.extraJavaOptions", v + " -DOPAQUE_LOCAL_SORT=OsortWhole"))
        Opaque_run()
      case NativeSpark =>
        NativeSpark_run()
      case other =>
        throw new IllegalArgumentException(s"unknown experiment '$other'")
    }
  }

  // Named wrappers, so the dispatch above reads as a table and the imports stay local.
  private def Rya_run(): Unit = _root_.Rya.RyaJobsClusters.main(Array.empty)
  private def Weave_run(): Unit = _root_.Weave.WeaveJobsClusters.main(Array.empty)
  private def Opaque_run(): Unit = _root_.Opaque.OpaqueJobsClusters.main(Array.empty)
  private def NativeSpark_run(): Unit = _root_.NativeSpark.NativeSparkJobsClusters.main(Array.empty)

  def main(args: Array[String]): Unit = {
    val raw = sys.props.getOrElse("EXPERIMENTS", Rya)
    val requested = raw.split(",").map(_.trim).filter(_.nonEmpty)
    if (requested.isEmpty) {
      println(Console.RED + "[Main] EXPERIMENTS is empty. Nothing to run." + Console.RESET)
      return
    }

    val resolved = requested.map { r =>
      byName.getOrElse(norm(r), throw new IllegalArgumentException(
        s"unknown EXPERIMENTS entry '$r'. Known: ${Known.mkString(", ")}"))
    }

    // REDUCER_JOBS as the group configured it. Every arm gets its own filtered copy, so keep the
    // original to filter from again for the next arm.
    val allJobs = sys.props.getOrElse("REDUCER_JOBS", "")
    // "" is a real job: the shuffle-only run. split drops a trailing empty field but keeps a leading
    // one, which is why ",globalsort" means "shuffle-only, then globalsort".
    val allJobsList = allJobs.split(",", -1).map(j => canonicalJob(j.trim.toLowerCase))
    val unknownJobs = allJobsList.filterNot(KnownJobs.contains)
    require(unknownJobs.isEmpty,
      s"Unknown REDUCER_JOBS: ${unknownJobs.mkString(", ")}. Known: ${KnownJobs.toSeq.sorted.mkString(", ")}")

    val originalSort = sys.props.get("OPAQUE_LOCAL_SORT")
    val originalExecutorOptions = sys.props.get("spark.executor.extraJavaOptions")
    val originalResultCsvPath = sys.props.get("RESULT_CSV_PATH")
    val executorOptions = sys.props.get("ALL_ARMS_EXECUTOR_JAVA_OPTIONS").orElse(originalExecutorOptions)

    println("=========================================================================")
    println(Console.GREEN + s">>> 4-ARMS DRIVER | EXPERIMENTS = ${resolved.mkString(", ")}" + Console.RESET)
    println(s"    REDUCER_JOBS = ${allJobsList.map(j => if (j.isEmpty) "(shuffle-only)" else j).mkString(", ")}")
    println(s"    INPUT_FILES  = ${sys.props.getOrElse("INPUT_FILES", "")}")
    println(s"    NUM_WORKERS  = ${sys.props.getOrElse("NUM_WORKERS", "")}")
    println(s"    REPETITIONS  = ${sys.props.getOrElse("REPETITIONS", "1")}")
    println("=========================================================================")

    val started = System.nanoTime()
    var ran = 0
    var skipped = 0

    try {
      for ((name, idx) <- resolved.zipWithIndex) {
        val unsupported = UnsupportedJobs.getOrElse(name, Set.empty[String])
        val samplingOnly = if (SamplingArms.contains(name)) Set.empty[String] else SamplingOnlyJobs
        val keep = allJobsList.filterNot(j => unsupported.contains(j) || samplingOnly.contains(j))
        val dropped = allJobsList.filter(unsupported.contains)
        val droppedSampling = allJobsList.filter(samplingOnly.contains)

        if (dropped.nonEmpty) {
          println(Console.YELLOW + s"[Main] $name cannot run: ${dropped.mkString(", ")} - dropped from " +
                  "its REDUCER_JOBS (per-key non-associative reduce)." + Console.RESET)
        }
        if (droppedSampling.nonEmpty) {
          println(Console.YELLOW + s"[Main] $name cannot run: ${droppedSampling.mkString(", ")} - dropped from " +
                  "its REDUCER_JOBS (SAMPLING histogram job, Rya and Weave only)." + Console.RESET)
        }

        if (keep.isEmpty) {
          println(Console.YELLOW + s"[Main] $name has no runnable job left in this group. Skipped." + Console.RESET)
          skipped += 1
        } else {
          val jobs = keep.mkString(",")
          println(Console.MAGENTA + "\n\n\n")
          println("####################################################################################################")
          println(s"#  EXPERIMENT ${idx + 1} / ${resolved.length}   ARM = $name")
          println(s"#  REDUCER_JOBS = ${keep.map(j => if (j.isEmpty) "(shuffle-only)" else j).mkString(", ")}")
          println(s"#  result_plot/$name.csv")
          println("####################################################################################################" + Console.RESET)
          val t0 = System.nanoTime()
          // An arm failure ends the driver. The run script rolls back rows from this attempt
          // before retrying the whole group.
          runArm(name, jobs, executorOptions)
          ran += 1
          println(Console.GREEN + f"[Main] $name finished in ${(System.nanoTime() - t0) / 1e9}%.1f s" + Console.RESET)
        }
      }
    } finally {
      sys.props.put("REDUCER_JOBS", allJobs)
      restoreProperty("OPAQUE_LOCAL_SORT", originalSort)
      restoreProperty("spark.executor.extraJavaOptions", originalExecutorOptions)
      restoreProperty("RESULT_CSV_PATH", originalResultCsvPath)
    }

    println("=========================================================================")
    println(Console.GREEN + f">>> 4-ARMS DRIVER DONE: $ran arm(s) run, $skipped skipped, " +
            f"${(System.nanoTime() - started) / 1e9}%.1f s total" + Console.RESET)
    println("=========================================================================")
  }
}
