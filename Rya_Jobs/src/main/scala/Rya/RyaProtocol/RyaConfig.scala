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
    storeInCache: Boolean,
    checkCorrectness: Boolean,
    saveResult: Boolean,
    repetitions: Int,
    jobType: String,       // Current Reducer-side Job
    docIDColumnIndex: Int  // used only for InvertedIndex
)

object RyaConfig {
  // Dynamically load Configurations for Rya
  def load(N: Int, numUniqueKeys: Int, isPrint: Boolean = true): RyaConfig = {

    // Dynamically loads CURRENT_INPUT_FILE and CURRENT_KEY_COLUMN_NAME set by the loop
    val inputFile = sys.props.getOrElse("CURRENT_INPUT_FILE", "Weaver_0.csv")
    val keyColumnName = sys.props.getOrElse("CURRENT_KEY_COLUMN_NAME", "column0")
    
    val osortAlgo = sys.props.getOrElse("OSORT_ALGO", "bitonic").toLowerCase
    val oshuffleAlgo = sys.props.getOrElse("OSHUFFLE_ALGO", "orshuffle").toLowerCase
    val ocompactAlgo = sys.props.getOrElse("OCOMPACT_ALGO", "orcompact").toLowerCase
    // Histogram method: OHIST (Algorithms 1-3) or the single-sort Sort+Align.
    // HistogramMethod reads the same property; this copy is for reporting.
    val ohistMethod = sys.props.getOrElse("OHIST_METHOD", "ohist").toLowerCase.trim
    
    // Dynamically loads NUM_WEAVERS and NUM_REDUCERS set by the NumNodes loop
    val numWeavers = sys.props.getOrElse("NUM_WEAVERS", "4").toInt
    val numReducers = sys.props.getOrElse("NUM_REDUCERS", "4").toInt
    val sparkCores = sys.props.getOrElse("SPARK_CORES", "4")
    
    // Rya Parameters
    val batchSizeStr = sys.props.getOrElse("BATCH_SIZE", "numUniqueKeys")
    val alpha = sys.props.getOrElse("ALPHA", "1.5").toDouble
    
    val checkCorrectness = sys.props.getOrElse("CHECK_CORRECTNESS", "true").toBoolean
    val saveResult = sys.props.getOrElse("SAVE_RESULT", "true").toBoolean
    var storeInCache = sys.props.getOrElse("STORE_IN_CACHE", "true").toBoolean
    // "STORE_IN_CACHE" will automatically set to be "true" when any of the following 2 is "true".
    if (checkCorrectness || saveResult) {
      storeInCache = true
    }
    val repetitions = sys.props.getOrElse("REPETITIONS", "1").toInt
    
    // The specific Job to run (e.g., "globalsort", "median", "pagerank", ...)
    // Dynamically loads CURRENT_REDUCER_JOB set by the loop
    val jobType = sys.props.getOrElse("CURRENT_JOB", "").toLowerCase
    
    // Specify which column do you want to consider as docID when processing invertedIndex Job.
    // Must be an integer, the index of the column you want.
    val docIDColumnIndex = sys.props.getOrElse("DOC_ID_COLUMN_INDEX", "0").toInt
    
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
      println(Console.YELLOW + f"[Config] OHIST_METHOD         : $ohistMethod" + Console.RESET)
      println(Console.YELLOW + f"[Config] CURRENT_NUM_WEAVERS  : $numWeavers" + Console.RESET)
      println(Console.YELLOW + f"[Config] CURRENT_NUM_REDUCERS : $numReducers" + Console.RESET)
      println(Console.YELLOW + f"[Config] CURRENT_SPARK_CORES  : $sparkCores" + Console.RESET)
      println(f"[Config] BATCH_SIZES          : $k")
      println(f"[Config] NUM_BATCH            : $nBatches")
      println(Console.YELLOW + f"[Config] ALPHA                : $alpha" + Console.RESET)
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
