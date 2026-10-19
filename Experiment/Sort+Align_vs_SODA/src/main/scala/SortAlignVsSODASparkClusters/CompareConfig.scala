package SortAlignVsSODASparkClusters

// =================================================================================================
// Configuration of one run, as RyaConfig: the main loop writes the CURRENT_* properties and
// NUM_WORKERS / SPARK_CORES, load() reads them back with the static ones of the script.
// =================================================================================================
case class CompareConfig(
    inputFile: String,        // Current Input File
    keyColumnName: String,    // Current Key Column Name for Input File
    method: String,           // Current method (Methods.*)
    histEnd: String,          // "local": every node holds its local histogram; "global": the driver
                              // holds the dense global histogram H (HIST_END)
    osortImpl: String,        // "padded" or "recursive": every OSort of every method (OSORT_IMPL)
    bitonicBlockKB: String,   // cache-blocking budget of Rya's bitonic sorts (OSORT_IMPL=padded)
    ocompactAlgo: String,     // Sort+Align's OCompact / ReverseOCompact (as Rya_Jobs' OCOMPACT_ALGO)
    numWorkers: Int,          // Current Number of Nodes (SODA's N; Rya's weavers)
    sparkCores: String,
    numKeys: Int,             // k: the number of distinct keys, keys are in [0, k)
    checkCorrectness: Boolean,
    repetitions: Int
)

object CompareConfig {

  // Reads a system property, treating an EMPTY value as ABSENT (RyaConfig.prop).
  def prop(key: String, default: String): String = {
    val v = sys.props.getOrElse(key, default)
    if (v == null || v.trim.isEmpty) default else v
  }

  def load(numKeys: Int, isPrint: Boolean = true): CompareConfig = {
    val histEnd = prop("HIST_END", "global").trim.toLowerCase
    require(histEnd == "local" || histEnd == "global", s"HIST_END must be 'local' or 'global', got '$histEnd'")
    val osortImpl = prop("OSORT_IMPL", "padded").trim.toLowerCase
    require(osortImpl == "padded" || osortImpl == "recursive", s"OSORT_IMPL must be 'padded' or 'recursive', got '$osortImpl'")

    val config = CompareConfig(
      inputFile = prop("CURRENT_INPUT_FILE", "Weaver_0.csv"),
      keyColumnName = prop("CURRENT_KEY_COLUMN_NAME", "column0"),
      method = prop("CURRENT_METHOD", Methods.SORT_ALIGN),
      histEnd = histEnd,
      osortImpl = osortImpl,
      bitonicBlockKB = prop("BITONIC_BLOCK_KB", "64"),
      ocompactAlgo = prop("OCOMPACT_ALGO", "orcompact"),
      numWorkers = prop("NUM_WEAVERS", "4").toInt,
      sparkCores = prop("SPARK_CORES", "4"),
      numKeys = numKeys,
      checkCorrectness = prop("CHECK_CORRECTNESS", "true").toBoolean,
      repetitions = prop("REPETITIONS", "1").toInt
    )

    if (isPrint) {
      println(f"[Config] =================================================")
      println(Console.YELLOW + f"[Config] CURRENT_INPUT_FILE   : ${config.inputFile}" + Console.RESET)
      println(Console.YELLOW + f"[Config] CURRENT_KEY_COLUMN   : ${config.keyColumnName}" + Console.RESET)
      println(Console.YELLOW + f"[Config] CURRENT_METHOD       : ${config.method}" + Console.RESET)
      println(Console.YELLOW + f"[Config] HIST_END             : ${config.histEnd}" +
              (if (config.histEnd == "local") "   (every node holds its local histogram; no communication)"
               else "   (the trusted driver holds the dense global histogram H)") + Console.RESET)
      println(Console.YELLOW + f"[Config] OSORT_IMPL           : ${config.osortImpl}" +
              (if (config.osortImpl == "padded") "   (Rya's bitonic sort, padded to a power of two)"
               else "   (bitonic sort on arbitrary sizes, recursive: SODA paper Sec. 4.1)") + Console.RESET)
      println(Console.YELLOW + f"[Config] CURRENT_NUM_WORKERS  : ${config.numWorkers}" + Console.RESET)
      println(Console.YELLOW + f"[Config] CURRENT_SPARK_CORES  : ${config.sparkCores}" + Console.RESET)
      println(f"[Config] NUM_KEYS (k)         : ${config.numKeys}")
      println(f"[Config] BITONIC_BLOCK_KB     : ${config.bitonicBlockKB}")
      println(f"[Config] OCOMPACT_ALGO        : ${config.ocompactAlgo}   (Sort+Align)")
      println(f"[Config] SPARK_COMPRESSION    : ${sys.props.getOrElse("SPARK_COMPRESSION", "false")}   (shuffle / spill / broadcast / rdd; off because compressed length leaks the key distribution)")
      println(f"[Config] CHECK_CORRECT        : ${config.checkCorrectness}")
      println(f"[Config] REPETITIONS          : ${config.repetitions}")
      println(f"[Config] =================================================\n\n")
    }
    config
  }
}
