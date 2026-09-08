package Opaque

/**
 * Configuration for the Opaque (NSDI'17) baseline.
 *
 * Note what is deliberately ABSENT compared to WeaveConfig / RyaConfig:
 *   - alpha : Weave and Rya use a capacity multiplier to size the dummy padding per reducer.
 *             Opaque has no such parameter. Its padding is s*r - N where r is a public function of
 *             N and s alone (Sec. 5.1.2), so the padding volume cannot be tuned and cannot depend
 *             on the key distribution.
 *   - beta  : Weave samples the histogram at rate beta. Opaque builds no histogram.
 *   - delta : Weave compensates for the sampling variance of beta. Not applicable.
 *   - numWeavers : Opaque has no weaver layer. Mappers feed the column sort directly and the s
 *             column sort partitions ARE the reducers, so only numReducers exists.
 *
 * The Opaque-specific knobs are the oblivious memory of Sec. 3.2 and the Sec. 5.1.1 branch it
 * selects. `omSizeMB` is the only physically meaningful size: `omRecordBytes` is an accounting
 * rate that turns it into a record count, and `sortBlockKB` is an optional direct override of the
 * derived block size (the quantity Opaque's Fig. 10b sweeps). See INTRASORT for the details.
 */
case class OpaqueConfig(
    inputFile: String,     // Current Input File
    keyColumnName: String, // Current Key Column Name for Input File
    numReducers: Int,      // s, the number of column sort partitions == the number of reducers
    sparkCores: String,    // Current Number of Nodes
    localSort: String,     // Opaque Sec. 5.1.1 branch: QuickSortWhole | IntraSort | OsortWhole
    omSizeMB: Int,         // Opaque Sec. 3.2: size of the oblivious memory; drives mode bitonic
    omRecordBytes: Int,    // accounting rate: bytes ONE in-flight record occupies in the OM
    sortBlockKB: Int,      // optional direct block-size override (Opaque Fig. 10b); 0 = derive from OM
    globalSeed: Long,
    storeInCache: Boolean,
    checkCorrectness: Boolean,
    saveResult: Boolean,
    repetitions: Int,
    jobType: String,       // Current Reducer-side Job
    docIDColumnIndex: Int  // used only for InvertedIndex
)

object OpaqueConfig {
  // Dynamically load Configurations for Opaque
  def load(isPrint: Boolean = true): OpaqueConfig = {
    // Dynamically loads CURRENT_INPUT_FILE and CURRENT_KEY_COLUMN_NAME set by the loop
    val inputFile = sys.props.getOrElse("CURRENT_INPUT_FILE", "Weaver_0.csv")
    val keyColumnName = sys.props.getOrElse("CURRENT_KEY_COLUMN_NAME", "column0")

    // Dynamically loads NUM_REDUCERS set by the NumNodes loop.
    // NUM_WEAVERS is still accepted as an alias so the same driver scripts work across baselines,
    // but Opaque has no weaver layer: the value is only used as s, the number of columns.
    val numReducers = sys.props.getOrElse("NUM_REDUCERS", sys.props.getOrElse("NUM_WEAVERS", "3")).toInt
    val sparkCores = sys.props.getOrElse("SPARK_CORES", "3")

    // Opaque Sec. 5.1.1 / 3.2. With OPAQUE_LOCAL_SORT=quicksort the OM is assumed to hold a whole
    // column and OM_SIZE_MB is only recorded; with bitonic it sets the block size.
    val localSort = INTRASORT.modeLabel
    val omSizeMB = INTRASORT.omSizeMB
    val omRecordBytes = INTRASORT.omRecordBytes
    val sortBlockKB = INTRASORT.sortBlockKB
    val globalSeed = sys.props.getOrElse("GLOBAL_SEED", "42").toLong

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

    val config = OpaqueConfig(
      inputFile = inputFile,
      keyColumnName = keyColumnName,
      numReducers = numReducers,
      sparkCores = sparkCores,
      localSort = localSort,
      omSizeMB = omSizeMB,
      omRecordBytes = omRecordBytes,
      sortBlockKB = sortBlockKB,
      globalSeed = globalSeed,
      storeInCache = storeInCache,
      checkCorrectness = checkCorrectness,
      saveResult = saveResult,
      repetitions = repetitions,
      jobType = jobType,
      docIDColumnIndex = docIDColumnIndex
    )

    // Only print config details if isPrint is true
    if (isPrint) {
      println(f"[Config] =================================================")
      println(Console.YELLOW + f"[Config] CURRENT_INPUT_FILE   : $inputFile" + Console.RESET)
      println(Console.YELLOW + f"[Config] CURRENT_KEY_COLUMN   : $keyColumnName" + Console.RESET)
      println(Console.YELLOW + f"[Config] CURRENT_NUM_REDUCERS : $numReducers   (= s, the number of column sort partitions)" + Console.RESET)
      println(Console.YELLOW + f"[Config] CURRENT_SPARK_CORES  : $sparkCores" + Console.RESET)
      println(Console.YELLOW + f"[Config] ALPHA / BETA / DELTA : n/a  (Opaque has no padding factor, no histogram sampling)" + Console.RESET)
      println(Console.YELLOW + f"[Config] OPAQUE_LOCAL_SORT    : $localSort   (Sec. 5.1.1 intra-machine sort)" + Console.RESET)
      println(f"[Config] OM_SIZE_MB           : $omSizeMB   (Sec. 3.2 oblivious memory; 0 = column always fits)")
      println(f"[Config] OM_RECORD_BYTES      : $omRecordBytes   (bytes per in-flight record, MB -> record count)")
      println(f"[Config] SORT_BLOCK_KB        : $sortBlockKB   (0 = derive the block size from OM_SIZE_MB / 2)")
      println(f"[Config] GLOBAL_SEED          : $globalSeed")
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
