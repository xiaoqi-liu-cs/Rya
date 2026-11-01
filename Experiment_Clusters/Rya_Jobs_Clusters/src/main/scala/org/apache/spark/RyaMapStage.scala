package org.apache.spark

/**
 * Access to SparkContext.submitMapStage (private[spark]) for OALLOC.realCountsFromOALLOC (2026-10-28): it runs only
 * the map side of a shuffle, OALLOC here, and registers its output, so the reducer job that follows reuses it instead
 * of running OALLOC again. The weavers' real_counts, gathered by an accumulator during that stage, then reach the
 * master before the reducers start (Global Median; with SAMPLING=true also CHECK_CORRECTNESS).
 * It lives in package org.apache.spark only because submitMapStage is private[spark].
 */
object RyaMapStage {
  def run[K, V, C](sc: SparkContext, dep: ShuffleDependency[K, V, C]): MapOutputStatistics =
    sc.submitMapStage(dep).get()
}
