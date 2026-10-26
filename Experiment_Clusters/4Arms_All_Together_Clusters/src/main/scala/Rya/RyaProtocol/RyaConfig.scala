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
    histPadding: Boolean,  // SAMPLING only: local histograms padded to ceil(beta * n/w) entries
    beta: Double,          // sampling rate (1 when SAMPLING=false)
    globalSeed: Long,      // PRG seed of the sampling, GLOBAL_SEED ^ weaver, as in Weave
    bitonicVersion: String, // "padded" or "recursive" bitonic sort (OSORT_ALGO=bitonic)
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
    val ohistMethod = prop("OHIST_METHOD", "ohist").toLowerCase.trim
    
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
    // No DELTA: every reducer receives n_r pairs either way (SampledHistogram.sampledCapacity).
    // The samplinghistogram job always samples (it is the histogram for an unknown k).
    val samplingSet = prop("SAMPLING", "false").toBoolean
    val jobForSampling = prop("CURRENT_JOB", "").toLowerCase
    val sampling = (samplingSet && jobForSampling != "histogram") || jobForSampling == "samplinghistogram"
    val histPaddingSet = prop("HIST_PADDING", "false").toBoolean
    val histPadding = sampling && histPaddingSet   // the k-slot histogram already has the public length k
    val betaSet = prop("BETA", "0.01").toDouble
    val beta = if (sampling) betaSet else 1.0
    require(beta > 0.0 && beta <= 1.0, s"BETA must be in (0, 1], got $beta")
    val globalSeed = prop("GLOBAL_SEED", "42").toLong
    val bitonicVersion = if (RecursiveBitonicSort.enabled) "recursive" else "padded"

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
              (if (sampling) "   (not used: SAMPLING=true builds its local histogram by Sort-Count)" else "") + Console.RESET)
      println(Console.YELLOW + f"[Config] CURRENT_NUM_WEAVERS  : $numWeavers" + Console.RESET)
      println(Console.YELLOW + f"[Config] CURRENT_NUM_REDUCERS : $numReducers" + Console.RESET)
      println(Console.YELLOW + f"[Config] CURRENT_SPARK_CORES  : $sparkCores" + Console.RESET)
      println(f"[Config] BATCH_SIZES          : $k")
      println(f"[Config] NUM_BATCH            : $nBatches")
      println(Console.YELLOW + f"[Config] ALPHA                : $alpha" + Console.RESET)
      println(Console.YELLOW + f"[Config] BITONIC_VERSION      : $bitonicVersion" + Console.RESET)
      println(Console.YELLOW + f"[Config] SAMPLING             : $sampling" +
              (if (sampling) f"   (sampled histogram: BETA = $beta, GLOBAL_SEED = $globalSeed; " +
                             "local histogram by Sort-Count)"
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
