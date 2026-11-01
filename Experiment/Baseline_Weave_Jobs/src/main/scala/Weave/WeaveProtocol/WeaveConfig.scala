package Weave

case class WeaveConfig(
    inputFile: String,     // Current Input File
    keyColumnName: String, // Current Key Column Name for Input File
    numWeavers: Int,       // Current Number of Nodes
    numReducers: Int,      // Current Number of Nodes
    sparkCores: String,    // Current Number of Nodes
    alpha: Double,         // Capacity multiplier (e.g., 2)
    beta: Double,          // Histogram sampling factor (e.g., 0.01)
    delta: Double,         // Noise compensation for sampling variance (e.g., 0.05)
    sampling: Boolean,     // true: sampled histogram with beta (WeaveProtocolSampling); false: beta = 1
    histPadding: Boolean,  // true: local histograms padded to ceil(beta * n/w) entries, h-hat to w times that
    globalSeed: Long,
    storeInCache: Boolean,
    checkCorrectness: Boolean,
    saveResult: Boolean,
    repetitions: Int,
    jobType: String,       // Current Reducer-side Job
    docIDColumnIndex: Int  // used only for InvertedIndex
)

object WeaveConfig {

  final val HISTOGRAM_K_N = "histogram-k=n"
  def canonicalJob(job: String): String = if (job == "samplinghistogram") HISTOGRAM_K_N else job


  /**
   * Reads a system property, treating an EMPTY value as ABSENT.
   *
   * A run script that passes -DFOO="$FOO" for a variable it never exported sets the property to the
   * empty string. sys.props.getOrElse then returns "" instead of the default, and the caller's
   * .toInt / .toLong throws deep inside the job with a message that names neither the property nor
   * the script. Falling back to the default here turns that scripting slip into a visible default.
   */
  private def prop(key: String, default: String): String = {
    val v = sys.props.getOrElse(key, default)
    if (v == null || v.trim.isEmpty) default else v
  }
  // Dynamically load Configurations for Rya
  def load(isPrint: Boolean = true): WeaveConfig = {
    // Dynamically loads CURRENT_INPUT_FILE and CURRENT_KEY_COLUMN_NAME set by the loop
    val inputFile = prop("CURRENT_INPUT_FILE", "Weaver_0.csv")
    val keyColumnName = prop("CURRENT_KEY_COLUMN_NAME", "column0")
    
    // Dynamically loads NUM_WEAVERS and NUM_REDUCERS set by the NumNodes loop
    val numWeavers = prop("NUM_WEAVERS", "3").toInt
    val numReducers = prop("NUM_REDUCERS", "3").toInt
    val sparkCores = prop("SPARK_CORES", "3")
    
    val alpha = prop("ALPHA", "2").toDouble
    // SAMPLING="true": the sampled histogram of Sec. 3.4 with BETA. SAMPLING="false" (default, the version used
    // so far): the exact histogram, i.e. BETA = 1 whatever the script sets.
    // The histogram job always takes BETA = 1: its result IS the HIST phase's histogram.
    // No DELTA (removed 2026-10-26): in Alg. 1 the fakes are computed from h-hat, so (1 + delta) * kv_tot only
    // added the same delta * kv_tot fakes to every reducer and changed neither correctness nor how far a
    // reducer's total departs from the quota (actual - estimated reals). delta = 0, as all runs before used.
    // The histogram-k=n job always samples (it is the histogram for an unknown k).
    val samplingSet = prop("SAMPLING", "false").toBoolean
    val jobForSampling = prop("CURRENT_JOB", "").toLowerCase
    /** The exact histogram for an unknown k (always sampled); "samplinghistogram" is its old name. */
    val sampling = (samplingSet && jobForSampling != "histogram") || jobForSampling == HISTOGRAM_K_N
    val histPadding = prop("HIST_PADDING", "false").toBoolean
    val betaSet = prop("BETA", "0.01").toDouble
    val beta = if (sampling) betaSet else 1.0
    val delta = 0.0
    require(beta > 0.0 && beta <= 1.0, s"BETA must be in (0, 1], got $beta")
    val globalSeed = prop("GLOBAL_SEED", "42").toLong
    
    val checkCorrectness = prop("CHECK_CORRECTNESS", "true").toBoolean
    val saveResult = prop("SAVE_RESULT", "true").toBoolean
    var storeInCache = prop("STORE_IN_CACHE", "true").toBoolean
    // "STORE_IN_CACHE" will automatically set to be "true" when any of the following 2 is "true".
    if (checkCorrectness || saveResult) {
      storeInCache = true
    }
    val repetitions = prop("REPETITIONS", "1").toInt
    
    // The specific Job to run (e.g., "globalsort", "median", "pagerank", ...)
    // Dynamically loads CURRENT_REDUCER_JOB set by the loop
    val jobType = prop("CURRENT_JOB", "").toLowerCase
    
    // Specify which column do you want to consider as docID when processing invertedIndex Job.
    // Must be an integer, the index of the column you want.
    val docIDColumnIndex = prop("DOC_ID_COLUMN_INDEX", "0").toInt
    
    val config = WeaveConfig(
      inputFile = inputFile,
      keyColumnName = keyColumnName,
      numWeavers = numWeavers,
      numReducers = numReducers,
      sparkCores = sparkCores,
      alpha = alpha,
      beta = beta,
      delta = delta,
      sampling = sampling,       // SAMPLING option
      histPadding = histPadding, // HIST_PADDING option
      globalSeed = globalSeed,
      storeInCache = storeInCache,
      checkCorrectness = checkCorrectness,
      saveResult=saveResult,
      repetitions=repetitions,
      jobType=jobType,
      docIDColumnIndex=docIDColumnIndex
    )

    // Only print config details if isPrint is true
    if (isPrint) {
      println(f"[Config] =================================================")
      println(Console.YELLOW + f"[Config] CURRENT_INPUT_FILE   : $inputFile" + Console.RESET)
      println(Console.YELLOW + f"[Config] CURRENT_KEY_COLUMN   : $keyColumnName" + Console.RESET)
      println(Console.YELLOW + f"[Config] CURRENT_NUM_WEAVERS  : $numWeavers" + Console.RESET)
      println(Console.YELLOW + f"[Config] CURRENT_NUM_REDUCERS : $numReducers" + Console.RESET)
      println(Console.YELLOW + f"[Config] CURRENT_SPARK_CORES  : $sparkCores" + Console.RESET)
      println(Console.YELLOW + f"[Config] ALPHA                : $alpha" + Console.RESET)
      println(Console.YELLOW + f"[Config] SAMPLING             : $sampling" +
              (if (sampling) "   (sampled histogram, Weave Sec. 3.4)" else "   (exact histogram: BETA = 1)") + Console.RESET)
      if (samplingSet && !sampling)
        println(Console.YELLOW + "[Config]                        SAMPLING=true is ignored by the histogram job (BETA = 1)" + Console.RESET)
      else if (!sampling && betaSet != 1.0)
        println(Console.YELLOW + f"[Config]                        BETA=$betaSet from the script is not used" + Console.RESET)
      println(Console.YELLOW + f"[Config] HIST_PADDING         : $histPadding" + Console.RESET)
      println(f"[Config] BETA                 : $beta")
      println(f"[Config] DELTA                : $delta")
      println(f"[Config] GLOBAL_SEED          : $globalSeed")
      println(f"[Config] SPARK_COMPRESSION    : ${sys.props.getOrElse("SPARK_COMPRESSION", "false")}   (shuffle / spill / broadcast / rdd; off because compressed length leaks the key distribution)")
      println(f"[Config] STORE_IN_CACHE       : $storeInCache")
      println(f"[Config] CHECK_CORRECT        : $checkCorrectness")
      println(f"[Config] SAVE_RESULT          : $saveResult")
      println(f"[Config] REPETITIONS          : $repetitions")
      println(Console.YELLOW + f"[Config] CURRENT_REDUCER_JOB  : $jobType" + Console.RESET)
      println(f"[Config] DOC_ID_COLUMN        : $docIDColumnIndex")
      println(f"[Config] =================================================\n\n")
    }

    config
  }
}
