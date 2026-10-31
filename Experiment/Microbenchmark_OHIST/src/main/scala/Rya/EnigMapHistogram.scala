package Rya

final class EnigMapHistogramMetrics {
  var inputPreparationNs: Long = 0L
  var mapConstructionNs: Long = 0L
  var initializationNs: Long = 0L
  var updateNs: Long = 0L
  var readbackNs: Long = 0L
}

object EnigMapHistogram {
  /**
    * Build a zero-valued EnigMap entry for every key in `keyUniverse`, increment
    * one counter per input record, then read the counts back in key order.
    *
    * The caller supplies the full public key universe. Records can be a prefix
    * of the source data, in which case keys absent from that prefix remain zero.
    */
  def run(
      inputKeys: Array[Int],
      keyUniverse: Array[Int],
      pageSize: Int = 8192,
      metrics: EnigMapHistogramMetrics = null
  ): Array[(Int, Int)] = {
    require(keyUniverse.nonEmpty, "EnigMap histogram requires at least one key")
    require(!keyUniverse.contains(Int.MaxValue),
      "Int.MaxValue is reserved as EnigMap's super-root key")

    val tPrepare = System.nanoTime()
    val initialData = new Array[(Int, Int)](keyUniverse.length)
    var i = 0
    while (i < keyUniverse.length) {
      initialData(i) = (keyUniverse(i), 0)
      i += 1
    }
    if (metrics != null) metrics.inputPreparationNs += System.nanoTime() - tPrepare

    val tConstruction = System.nanoTime()
    val enigMap = new EnigMap(initialData, Z = 4, maxCapacity = keyUniverse.length, pageSize = pageSize)
    if (metrics != null) metrics.mapConstructionNs += System.nanoTime() - tConstruction
    try {
      val tInit = System.nanoTime()
      enigMap.initialize()
      if (metrics != null) metrics.initializationNs += System.nanoTime() - tInit

      val tUpdate = System.nanoTime()
      var missingKey = 0
      i = 0
      while (i < inputKeys.length) {
        val previousCount = enigMap.tree.SearchAndIncrement(inputKeys(i))
        // Accumulate the error without branching on a query result in the hot loop.
        missingKey |= (previousCount >>> 31) & 1
        i += 1
      }
      if (metrics != null) metrics.updateNs += System.nanoTime() - tUpdate

      val tReadback = System.nanoTime()
      val histogram = new Array[(Int, Int)](keyUniverse.length)
      i = 0
      while (i < keyUniverse.length) {
        histogram(i) = (keyUniverse(i), enigMap.tree.SearchOrUpdate(keyUniverse(i), 0, isUpdate = false))
        i += 1
      }
      if (metrics != null) metrics.readbackNs += System.nanoTime() - tReadback

      if (missingKey != 0) {
        throw new IllegalArgumentException("input contains a key outside the initialized EnigMap key universe")
      }
      histogram
    } finally {
      enigMap.free()
    }
  }
}
