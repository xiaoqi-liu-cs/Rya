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
    globalSeed: Long,
    storeInCache: Boolean,
    checkCorrectness: Boolean,
    saveResult: Boolean,
    repetitions: Int,
    jobType: String,       // Current Reducer-side Job
    docIDColumnIndex: Int  // used only for InvertedIndex
)

object WeaveConfig {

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
    val beta = prop("BETA", "0.01").toDouble
    val delta = prop("DELTA", "0.05").toDouble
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
