package NativeSpark

case class NativeSparkConfig(
    inputFile: String,     // Current Input File
    keyColumnName: String, // Current Key Column Name for Input File
    numWeavers: Int,       // Current Number of Workers
    numReducers: Int,      // Current Number of Workers
    sparkCores: String,    // Current Number of Workers
    storeInCache: Boolean,
    checkCorrectness: Boolean,
    saveResult: Boolean,
    repetitions: Int,
    jobType: String,       // Current Reducer-side Job
    docIDColumnIndex: Int  // used only for InvertedIndex
)

object NativeSparkConfig {
  // Dynamically load Configurations for Rya
  def load(isPrint: Boolean = true): NativeSparkConfig = {
    // Dynamically loads CURRENT_INPUT_FILE and CURRENT_KEY_COLUMN_NAME set by the loop
    val inputFile = sys.props.getOrElse("CURRENT_INPUT_FILE", "Weaver_0.csv")
    val keyColumnName = sys.props.getOrElse("CURRENT_KEY_COLUMN_NAME", "column0")
    
    // Dynamically loads NUM_REDUCERS set by the NumWorkers loop
    val numWeavers = sys.props.getOrElse("NUM_WEAVERS", "3").toInt
    val numReducers = sys.props.getOrElse("NUM_REDUCERS", "3").toInt
    val sparkCores = sys.props.getOrElse("SPARK_CORES", "3")
    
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
    
    val config = NativeSparkConfig(
      inputFile = inputFile,
      keyColumnName = keyColumnName,
      numWeavers = numWeavers,
      numReducers = numReducers,
      sparkCores = sparkCores,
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
      println(Console.YELLOW + f"[Config] CURRENT_NUM_MAPPERS  : $numWeavers" + Console.RESET)
      println(Console.YELLOW + f"[Config] CURRENT_NUM_REDUCERS : $numReducers" + Console.RESET)
      println(Console.YELLOW + f"[Config] CURRENT_SPARK_CORES  : $sparkCores" + Console.RESET)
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
