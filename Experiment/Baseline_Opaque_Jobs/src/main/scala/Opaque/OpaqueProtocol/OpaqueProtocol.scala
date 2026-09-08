package Opaque

// Spark dependencies
import org.apache.spark.SparkContext
import org.apache.spark.rdd.RDD

/**
 * Opaque (NSDI'17) oblivious MapReduce shuffle.
 *
 * Opaque's shuffle is a single primitive: the distributed oblivious sort of Sec. 5.1.2, realized as
 * Leighton's column sort. There is deliberately NO counterpart here to Weave's or Rya's phases:
 *
 *   - no random-shuffle phase. Opaque does not need one: column sort's traffic matrix is fixed by
 *     the public layout (s, r) alone, so it cannot leak which split a record came from.
 *   - no histogram phase, local or global. Opaque never counts keys before routing them.
 *   - no next-fit balanced allocation and no alpha. Opaque's Sec. 5.1.2 partition-balance property
 *     ("after a sort, a partition will have exactly the same number of items as before") delivers
 *     the equal traffic volumes structurally, so no data-dependent dummy injection is required.
 *     Consequently there is no alpha, beta or delta parameter anywhere in this baseline.
 *
 * The only padding is the public one of Sec. 5.1.2: the N intermediate key-value pairs are padded
 * to exactly s*r slots with dummies, where r is a function of N and s only.
 */
object OpaqueProtocol {

  // ===============================================================================================
  // Start Opaque Protocol
  // ===============================================================================================
  def runOpaque(
      recordsRDD: RDD[(Int, Array[String])],
      config: OpaqueConfig,
      numFields: Int,
      nGlobalTotal: Int,
      metrics: OpaqueMetrics
  )(implicit sc: SparkContext): (RDD[(Int, (Int, Array[String]))], COLUMNSORT.Layout) = {

    // ===============================================================================================
    // Step 1: Public layout (Opaque Sec. 5.1.2)
    // ===============================================================================================
    // "given a sequence of B input items, we split these items into s partitions, where each
    //  partition has exactly r items (with padding if necessary)"
    val layout = COLUMNSORT.layoutFor(nGlobalTotal, config.numReducers)

    println(s"\n      [OPAQUE 1] Column sort layout: s = ${layout.s} partitions x r = ${layout.r} rows " +
            f"= ${layout.totalSlots} slots for $nGlobalTotal real records " +
            f"(padding ${layout.totalSlots - nGlobalTotal} dummies, " +
            f"${layout.totalSlots / math.max(1, nGlobalTotal).toDouble}%.3fx).")
    println(s"      [OPAQUE 1] Opaque restriction r >= 2(s-1)^2 = ${2 * (layout.s - 1) * (layout.s - 1)}: " +
            (if (layout.r >= 2 * (layout.s - 1) * (layout.s - 1)) Console.GREEN + "satisfied" else Console.RED + "VIOLATED") +
            Console.RESET)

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
    val finalReducerRDD = COLUMNSORT.run(recordsRDD, layout, numFields, metrics.sortTimeAcc, metrics.shuffleTimeAcc)

    // Back to OpaqueJobs for Reducer-Side computation.
    (finalReducerRDD, layout)
  }
}
