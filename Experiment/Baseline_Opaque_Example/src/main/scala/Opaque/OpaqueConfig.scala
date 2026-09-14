package Opaque

/**
 * Configuration for the Opaque walkthrough.
 *
 * Note what is deliberately ABSENT compared to Rya's RyaConfig and Weave's WeaveConfig:
 *   - alpha : Rya and Weave use a capacity multiplier to size the dummy padding per reducer.
 *             Opaque has no such parameter. Its padding is s*r - N, where r is a public function of
 *             N and s alone (Sec. 5.1.2), so the padding volume cannot be tuned and cannot depend on
 *             the key distribution.
 *   - beta  : Weave samples the histogram at rate beta. Opaque builds no histogram at all.
 *   - delta : Weave compensates for that sampling variance. Not applicable.
 *   - batch size : Rya's OHIST processes the keys in batches. Opaque has no histogram phase.
 *
 * The only Opaque-specific knobs are the ones of Sec. 5.1.1 / 3.2, and they affect the
 * INTRA-MACHINE sort only, never the shuffle.
 */
case class OpaqueConfig(
    inputFile: String,
    keyColumnName: String,
    numWorkers: Int,      // s, the number of column sort partitions == the number of reducers
    localSort: String,    // QuickSortWhole | IntraSort | OsortWhole
    omSizeRecords: Int,   // Sec. 3.2 oblivious memory, in records. The ONE knob; block = OM / 2.
    verboseSort: Boolean,
    runAggregation: Boolean
)

object OpaqueConfig {
  def load(): OpaqueConfig = OpaqueConfig(
    inputFile = sys.props.getOrElse("INPUT_FILE", "Weaver_0.csv"),
    keyColumnName = sys.props.getOrElse("KEY_COLUMN_NAME", "column0"),
    numWorkers = sys.props.getOrElse("NUM_WORKERS", "3").toInt,
    localSort = INTRASORT.modeLabel,
    omSizeRecords = INTRASORT.omSizeRecords,
    verboseSort = sys.props.getOrElse("VERBOSE_SORT", "true").toBoolean,
    runAggregation = sys.props.getOrElse("RUN_AGGREGATION", "true").toBoolean
  )
}
