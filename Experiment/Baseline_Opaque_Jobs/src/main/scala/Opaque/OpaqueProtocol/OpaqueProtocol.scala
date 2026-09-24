package Opaque

// Spark dependencies
import org.apache.spark.SparkContext
import org.apache.spark.rdd.RDD

object OpaqueProtocol {

  // ===============================================================================================
  // Start Opaque Protocol
  // ===============================================================================================
  def runOpaque(
      // Records are fixed-width UTF-8 bytes before ColumnSort begins.  The
      // protocol keeps them opaque and only permutes references alongside the
      // key metadata.
      recordsRDD: RDD[(Int, Array[Byte])],
      config: OpaqueConfig,
      numFields: Int,
      nGlobalTotal: Int,
      metrics: OpaqueMetrics,
      recordWidth: Int   // PUBLIC wire width of every record column sort ships (FixedLengthText)
  // Returns (key, record) directly, the shape Rya and Weave return; the caller's .values strip is gone.
  )(implicit sc: SparkContext): (RDD[(Int, Array[Byte])], COLUMNSORT.Layout) = {

    // ===============================================================================================
    // Step 1: Public layout (Opaque Sec. 5.1.2)
    // ===============================================================================================
    // "given a sequence of B input items, we split these items into s partitions, where each partition has exactly r items (with padding if necessary)"
    val layout = COLUMNSORT.layoutFor(nGlobalTotal, config.numReducers)

    println("")
    COLUMNSORT.describeLayout(layout)

    // ===============================================================================================
    // Step 2: Column sort (Opaque Sec. 5.1.2, Fig. 4 - 8 steps, 4 deterministic network shuffles)
    // ===============================================================================================
    println(s"      [OPAQUE 1] Intra-machine sort (Sec. 5.1.1): ${INTRASORT.describe(layout.r)}")

    println(s"\n      [OPAQUE 2] Executing 8-step column sort across ${layout.s} workers " +
            s"(4 sorts + 4 deterministic shuffles)...")

    // Q: partitionBy triggers Spark's native, insecure ShuffleManager. Does this leak access patterns?
    // A: NO, for the same reason it does not in the Weave baseline, and here the argument is even
    //    simpler. Every one of column sort's shuffles routes an item by its CURRENT SLOT INDEX and
    //    never by its key, and each of the s columns always holds exactly r items. The traffic
    //    matrix between any pair of workers is therefore a function of the public (s, r) only, so an
    //    adversary watching the network switch sees byte-identical volumes for every dataset of the
    //    same size. This is the "exactly equal" network volume guarantee that Weave's paper
    //    attributes to Opaque.
    val finalReducerRDD = COLUMNSORT.run(recordsRDD, layout, numFields, recordWidth, metrics.sortTimeAcc, metrics.shuffleOutAcc, metrics.shuffleInAcc)

    // Back to OpaqueJobs for Reducer-Side computation.
    (finalReducerRDD, layout)
  }
}
