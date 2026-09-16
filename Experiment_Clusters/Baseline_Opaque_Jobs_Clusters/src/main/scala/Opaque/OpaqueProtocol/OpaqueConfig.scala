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
 * selects. `omSizeRecords` is the single knob of the intra-machine sort: a comparator holds two
 * blocks at once (Sec. 5.1.1), so one block is half of it. See INTRASORT for why it is denominated
 * in records rather than in bytes, and for the
 * derived block size (the quantity Opaque's Fig. 10b sweeps). See INTRASORT for the details.
 */
case class OpaqueConfig(
    inputFile: String,     // Current Input File
    keyColumnName: String, // Current Key Column Name for Input File
    numReducers: Int,      // s, the number of column sort partitions == the number of reducers
    sparkCores: String,    // Current Number of Nodes
    localSort: String,     // Opaque Sec. 5.1.1 branch: QuickSortWhole | IntraSort | OsortWhole
    omSizeRecords: Int,    // Opaque Sec. 3.2: size of the oblivious memory, in records. The ONE knob.
    storeInCache: Boolean,
    checkCorrectness: Boolean,
    saveResult: Boolean,
    repetitions: Int,
    jobType: String        // Current Reducer-side Job
)

object OpaqueConfig {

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
  // Dynamically load Configurations for Opaque
  def load(isPrint: Boolean = true): OpaqueConfig = {
    // Dynamically loads CURRENT_INPUT_FILE and CURRENT_KEY_COLUMN_NAME set by the loop
    val inputFile = prop("CURRENT_INPUT_FILE", "Weaver_0.csv")
    val keyColumnName = prop("CURRENT_KEY_COLUMN_NAME", "column0")

    // Dynamically loads NUM_REDUCERS set by the NumNodes loop.
    // NUM_WEAVERS is still accepted as an alias so the same driver scripts work across baselines,
    // but Opaque has no weaver layer: the value is only used as s, the number of columns.
    val numReducers = prop("NUM_REDUCERS", prop("NUM_WEAVERS", "3")).toInt
    val sparkCores = prop("SPARK_CORES", "3")

    // Opaque Sec. 5.1.1 / 3.2. With OPAQUE_LOCAL_SORT=quicksort the OM is assumed to hold a whole
    // column and OM_SIZE_RECORDS is only recorded; with IntraSort it sets the block size (OM / 2).
    val localSort = INTRASORT.modeLabel
    val omSizeRecords = INTRASORT.omSizeRecords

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

    val config = OpaqueConfig(
      inputFile = inputFile,
      keyColumnName = keyColumnName,
      numReducers = numReducers,
      sparkCores = sparkCores,
      localSort = localSort,
      omSizeRecords = omSizeRecords,
      storeInCache = storeInCache,
      checkCorrectness = checkCorrectness,
      saveResult = saveResult,
      repetitions = repetitions,
      jobType = jobType
    )

    // Only print config details if isPrint is true
    if (isPrint) {
      println(f"[Config] =================================================")
      println(Console.YELLOW + f"[Config] CURRENT_INPUT_FILE   : $inputFile" + Console.RESET)
      println(Console.YELLOW + f"[Config] CURRENT_KEY_COLUMN   : $keyColumnName" + Console.RESET)
      println(Console.YELLOW + f"[Config] CURRENT_NUM_REDUCERS : $numReducers   (= s, the number of column sort partitions)" + Console.RESET)
      println(Console.YELLOW + f"[Config] CURRENT_SPARK_CORES  : $sparkCores" + Console.RESET)
      println(Console.YELLOW + f"[Config] OPAQUE_LOCAL_SORT    : $localSort   (Sec. 5.1.1 intra-machine sort)" + Console.RESET)
      println(f"[Config] OM_SIZE_RECORDS      : $omSizeRecords   (Sec. 3.2 oblivious memory, in records; 0 = the column always fits)")
      // Spark compresses payloads before encrypting them, so a compressed length depends on the
      // plaintext. Dummy records are identical and the broadcast histogram IS the key
      // distribution, so compression is not oblivious and is kept off. See SPARK_COMPRESSION in
      // the run script for the full argument.
      println(f"[Config] SPARK_COMPRESSION    : ${sys.props.getOrElse("SPARK_COMPRESSION", "false")}   (shuffle / spill / broadcast / rdd; off because compressed length leaks the key distribution)")
      println(f"[Config] STORE_IN_CACHE       : $storeInCache")
      println(f"[Config] CHECK_CORRECT        : $checkCorrectness")
      println(f"[Config] SAVE_RESULT          : $saveResult")
      println(f"[Config] REPETITIONS          : $repetitions")
      println(Console.YELLOW + f"[Config] CURRENT_REDUCER_JOB  : $jobType" + Console.RESET)
      println(f"[Config] =================================================\n\n")
    }

    config
  }
}
