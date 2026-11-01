package Rya

import java.io.File

case class RyaConfig(
    inputFile: String,     // Current Input File
    keyColumnName: String, // Current Key Column Name for Input File
    osortAlgo: String,
    oshuffleAlgo: String,
    ocompactAlgo: String,
    ohistMethod: String,   // "ohist" or "sort+align"
    numWeavers: Int,       // Current Number of Nodes
    numReducers: Int,      // Current Number of Nodes
    sparkCores: String,    // Current Number of Nodes
    batchSize: Int,        // used for OHIST
    numBatches: Int,
    alpha: Double,         // used for OALLOC
    sampling: Boolean,     // true: sampled histogram (RyaProtocolSampling); false: OHIST / Sort+Align over k slots
    histPadding: Boolean,  // SAMPLING only: local histograms sent with one entry per sampled pair (|L~_y| entries)
    beta: Double,          // sampling rate (1 when SAMPLING=false)
    globalSeed: Long,      // PRG seed of the sampling, GLOBAL_SEED ^ weaver, as in Weave
    bitonicVersion: String, // "padded" or "recursive" bitonic sort (OSORT_ALGO=bitonic)
    samplingMethod: String, // SAMPLING only: "ohist_without_oalign" (default) or "sort+count"; "" when SAMPLING=false
    storeInCache: Boolean,
    checkCorrectness: Boolean,
    saveResult: Boolean,
    repetitions: Int,
    jobType: String,       // Current Reducer-side Job
    docIDColumnIndex: Int  // used only for InvertedIndex
)

object RyaConfig {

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

  /** The exact histogram for an unknown k (always sampled). "samplinghistogram" is its old name, still accepted. */
  final val HISTOGRAM_K_N = "histogram-k=n"
  def canonicalJob(job: String): String = if (job == "samplinghistogram") HISTOGRAM_K_N else job

  /** Whether `job` runs sampled: SAMPLING=true except for "histogram" (its result IS the k-slot histogram), and
    * always for "histogram-k=n". */
  def samplingFor(job: String): Boolean = {
    val samplingSet = prop("SAMPLING", "false").toBoolean
    (samplingSet && job != "histogram") || job == HISTOGRAM_K_N
  }

  /** OHIST_METHOD and SAMPLING_METHOD as set, "" when set empty. Unlike prop(), an EMPTY value is kept: it means
    * the method is not used. A property not passed at all takes its default: OHIST_METHOD "ohist" (as before
    * SAMPLING_METHOD existed), SAMPLING_METHOD "ohist_without_oalign" (paper Sec. 5.4). */
  def ohistMethodSet: String = sys.props.getOrElse("OHIST_METHOD", "ohist").trim.toLowerCase
  def samplingMethodSet: String =
    SampledHistogram.canonicalMethod(sys.props.getOrElse("SAMPLING_METHOD", SampledHistogram.OHIST_WITHOUT_OALIGN))

  /** The method the job's histogram is built with must be set: SAMPLING_METHOD when the job runs sampled,
    * OHIST_METHOD otherwise. Checked for every REDUCER_JOB at start-up (RyaJobs) and again in load. */
  def requireHistogramMethod(job: String): Unit = {
    val name = if (job.isEmpty) "(shuffle only)" else job
    if (samplingFor(job))
      require(SampledHistogram.SAMPLING_METHODS.contains(samplingMethodSet),
        s"REDUCER_JOB $name runs with SAMPLING=true and needs SAMPLING_METHOD = " +
        s"${SampledHistogram.SAMPLING_METHODS.mkString(" or ")}; it is '${sys.props.getOrElse("SAMPLING_METHOD", "")}'")
    else
      require(ohistMethodSet.nonEmpty,
        s"REDUCER_JOB $name builds the exact k-slot histogram (SAMPLING=false, or the histogram job) and needs " +
        s"OHIST_METHOD = ohist or sort+align; it is empty")
  }

  // Dynamically load Configurations for Rya
  def load(N: Int, numUniqueKeys: Int, isPrint: Boolean = true): RyaConfig = {

    // Dynamically loads CURRENT_INPUT_FILE and CURRENT_KEY_COLUMN_NAME set by the loop
    val inputFile = prop("CURRENT_INPUT_FILE", "Weaver_0.csv")
    val keyColumnName = prop("CURRENT_KEY_COLUMN_NAME", "column0")
    
    val osortAlgo = prop("OSORT_ALGO", "bitonic").toLowerCase
    val oshuffleAlgo = prop("OSHUFFLE_ALGO", "orshuffle").toLowerCase
    val ocompactAlgo = prop("OCOMPACT_ALGO", "orcompact").toLowerCase
    // Histogram method: OHIST (Algorithms 1-3) or the single-sort Sort+Align.
    // HistogramMethod reads the same property; this copy is for reporting.
    val ohistMethod = ohistMethodSet
    
    // Dynamically loads NUM_WEAVERS and NUM_REDUCERS set by the NumNodes loop
    val numWeavers = prop("NUM_WEAVERS", "4").toInt
    val numReducers = prop("NUM_REDUCERS", "4").toInt
    val sparkCores = prop("SPARK_CORES", "4")
    
    // Rya Parameters
    val batchSizeStr = prop("BATCH_SIZE", "numUniqueKeys")
    val alpha = prop("ALPHA", "1.5").toDouble
    // SAMPLING="true": the sampled histogram (RyaProtocolSampling), for k not public and declared k = n.
    // SAMPLING="false" (default, the version used so far): OHIST / Sort+Align over the k slots; BETA = 1.
    // The histogram job always takes BETA = 1: its result IS the histogram of the k slots.
    // The pairs every reducer receives follow OALLOC_SECURITY with and without sampling (OALLOC, RyaProtocolSampling).
    // The histogram-k=n job always samples (it is the histogram for an unknown k).
    val samplingSet = prop("SAMPLING", "false").toBoolean
    val jobForSampling = prop("CURRENT_JOB", "").toLowerCase
    val sampling = samplingFor(canonicalJob(jobForSampling))
    requireHistogramMethod(canonicalJob(jobForSampling))
    val samplingMethod = if (sampling) samplingMethodSet else ""
    val histPaddingSet = prop("HIST_PADDING", "false").toBoolean
    val histPadding = sampling && histPaddingSet   // the k-slot histogram already has the public length k
    val betaSet = prop("BETA", "0.01").toDouble
    val beta = if (sampling) betaSet else 1.0
    require(beta > 0.0 && beta <= 1.0, s"BETA must be in (0, 1], got $beta")
    val globalSeed = prop("GLOBAL_SEED", "42").toLong
    val bitonicVersion = if (RecursiveBitonicSort.enabled) "recursive" else "padded"
    // OALLOC_SECURITY / LAMBDA, rejected early if misspelled; OALLOC reads them again in every executor.
    OALLOC.requireValidOptions()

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
    
    val (k, nBatches) = getBatchSizeAndNumBatches(N, numUniqueKeys, batchSizeStr)
    
    val config = RyaConfig(
      inputFile = inputFile,
      keyColumnName = keyColumnName,
      osortAlgo = osortAlgo,
      oshuffleAlgo = oshuffleAlgo,
      ocompactAlgo = ocompactAlgo,
      ohistMethod = ohistMethod,
      numWeavers = numWeavers,
      numReducers = numReducers,
      sparkCores = sparkCores,
      alpha = alpha,
      batchSize = k,
      numBatches = nBatches,
      // SAMPLING / HIST_PADDING / BITONIC_VERSION options
      sampling = sampling, histPadding = histPadding, beta = beta,
      globalSeed = globalSeed, bitonicVersion = bitonicVersion,
      samplingMethod = samplingMethod,   // SAMPLING_METHOD option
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
      println(Console.YELLOW + f"[Config] OSORT_ALGO           : $osortAlgo" + Console.RESET)
      println(f"[Config] OSHUFFLE_ALGO        : $oshuffleAlgo")
      println(f"[Config] OCOMPACT_ALGO        : $ocompactAlgo")
      println(Console.YELLOW + f"[Config] OHIST_METHOD         : $ohistMethod" +
              (if (sampling) "   (not used: SAMPLING=true, see SAMPLING_METHOD)" else "") + Console.RESET)
      println(Console.YELLOW + f"[Config] SAMPLING_METHOD      : $samplingMethod" +
              (if (sampling) "" else "   (not used: SAMPLING=false)") + Console.RESET)
      println(Console.YELLOW + f"[Config] CURRENT_NUM_WEAVERS  : $numWeavers" + Console.RESET)
      println(Console.YELLOW + f"[Config] CURRENT_NUM_REDUCERS : $numReducers" + Console.RESET)
      println(Console.YELLOW + f"[Config] CURRENT_SPARK_CORES  : $sparkCores" + Console.RESET)
      println(f"[Config] BATCH_SIZES          : $k")
      println(f"[Config] NUM_BATCH            : $nBatches")
      println(Console.YELLOW + f"[Config] ALPHA                : $alpha" + Console.RESET)
      println(Console.YELLOW + f"[Config] BITONIC_VERSION      : $bitonicVersion" + Console.RESET)
      println(Console.YELLOW + f"[Config] OALLOC_SECURITY      : ${OALLOC.security}" +
              (if (OALLOC.lambdaOn) f"   (LAMBDA = ${OALLOC.lambda}%.0f: C(lambda) pairs per weaver-reducer pair)"
               else "   (quotas split n_r exactly, Next-Fit keeps a reserve)") + Console.RESET)
      println(Console.YELLOW + f"[Config] SAMPLING             : $sampling" +
              (if (sampling) f"   (sampled histogram: BETA = $beta, GLOBAL_SEED = $globalSeed; " +
                             s"local histogram by $samplingMethod)"   // SAMPLING_METHOD
               else "   (OHIST / Sort+Align over the k slots)") + Console.RESET)
      if (samplingSet && !sampling)
        println(Console.YELLOW + "[Config]                        SAMPLING=true is ignored by the histogram job (BETA = 1)" + Console.RESET)
      println(Console.YELLOW + f"[Config] HIST_PADDING         : $histPadding" +
              (if (histPaddingSet && !sampling) "   (HIST_PADDING=true applies only with SAMPLING=true)" else "") + Console.RESET)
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

  // We need to know numUniqueKeys (by loading file) first in order to calculate batchSize and num of batches.
  // Give some warning regarding BATCH_SIZE
  def getBatchSizeAndNumBatches(N: Int, numUniqueKeys: Int, batchSizeStr: String): (Int, Int) = {
    
    val k = if (batchSizeStr == "numUniqueKeys") {
      numUniqueKeys
    } else if (batchSizeStr.startsWith("numUniqueKeys/")) {
      val divisor = batchSizeStr.substring("numUniqueKeys/".length).toInt
      math.max(2, numUniqueKeys / divisor)
    } else {
      batchSizeStr.toInt
    }
    
    // Some warning
    if (k < 2) {
      println(Console.RED + "[Warning] Bin-and-Sum requires BATCH_SIZE >= 2 to form bucket pairs!" + Console.RESET)
    }
    if (k >= N) {
      println(Console.YELLOW + "[Warning] BATCH_SIZE >= input size (N). Only 1 batch will be processed (Very slow)." + Console.RESET)
    }
    if (k < numUniqueKeys) {
      println(Console.YELLOW + "[Warning] BATCH_SIZE < numUniqueKeys. Keys will be split across multiple batches (Less efficient)." + Console.RESET)
    }
    
    val numBatches = (N + k - 1) / k
    (k, numBatches)
  }
}
