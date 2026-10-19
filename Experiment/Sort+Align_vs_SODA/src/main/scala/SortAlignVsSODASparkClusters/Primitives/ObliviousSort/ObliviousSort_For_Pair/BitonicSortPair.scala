package SortAlignVsSODASparkClusters

// ============================================================================
// Bitonic sort of a non-negative Long `meta` array, moving a Long `payload`
// array in lockstep.
//
// Copied from Rya.BitonicSort_KeyCounterPair (New-Rya/Experiment/
// Microbenchmark_OHIST); the comparator network, block size, and padding are
// unchanged. The only difference is that every compare-exchange also swaps
// payload(idx1) and payload(idx2) with the same mask. It is needed where a
// record does not fit in one Long next to its sort key (the position-based
// sorts of SODA's local filter, Alg. 2 line 18).
//
// PRECONDITION: every meta value is non-negative (padding uses Long.MaxValue).
// The address sequence depends only on meta.length and BLOCK_STRIDE.
// ============================================================================
object BitonicSortPair {

  private val BLOCK_STRIDE: Int = {
    val kb =
      try sys.props.getOrElse("BITONIC_BLOCK_KB", "64").toInt
      catch { case _: NumberFormatException => 64 }
    val budget = kb.toLong * 1024L
    // Two Longs move per element.
    val bytesPerElement = 16L
    if (budget < 2L * bytesPerElement) 0
    else {
      val MAX_STRIDE = 1 << 26
      var s = 1
      while (s < MAX_STRIDE && 4L * s * bytesPerElement <= budget) s = s * 2
      s
    }
  }

  // Padding elements carry meta = Long.MaxValue and payload = padPayload. They can
  // tie with real elements whose meta is Long.MaxValue and swap with them, so
  // padPayload must be a value the caller treats as "no record" (-1 = EMPTY).
  def sort(meta: Array[Long], payload: Array[Long], padPayload: Long = -1L): Unit = {
    val n = meta.length
    require(payload.length == n, "BitonicSortPair: meta and payload must have the same length")
    if (n <= 1) return

    var paddedN = 1
    while (paddedN < n) paddedN *= 2

    val m = if (n == paddedN) meta else new Array[Long](paddedN)
    val p = if (n == paddedN) payload else new Array[Long](paddedN)
    if (n != paddedN) {
      System.arraycopy(meta, 0, m, 0, n)
      System.arraycopy(payload, 0, p, 0, n)
      var i = n
      while (i < paddedN) { m(i) = java.lang.Long.MAX_VALUE; p(i) = padPayload; i += 1 }
    }

    var k = 2
    while (k <= paddedN) {
      var j = k / 2
      while (j > BLOCK_STRIDE) {
        sweep(m, p, 0, paddedN, j, k)
        j /= 2
      }
      if (j > 0) {
        val blockSize = if (paddedN < 2 * BLOCK_STRIDE) paddedN else 2 * BLOCK_STRIDE
        var blockStart = 0
        while (blockStart < paddedN) {
          val blockEnd = blockStart + blockSize
          var jj = j
          while (jj > 0) {
            sweep(m, p, blockStart, blockEnd, jj, k)
            jj /= 2
          }
          blockStart += blockSize
        }
      }
      k *= 2
    }

    if (n != paddedN) {
      System.arraycopy(m, 0, meta, 0, n)
      System.arraycopy(p, 0, payload, 0, n)
    }
  }

  private def sweep(m: Array[Long], p: Array[Long], from: Int, until: Int, j: Int, k: Int): Unit = {
    var i = from
    while (i < until) {
      // Direction depends only on the public loop indices.
      val ascMask = if ((i & k) == 0) -1L else 0L
      var offset = 0
      while (offset < j) {
        val idx1 = i + offset
        val idx2 = idx1 + j
        val keyI = m(idx1)
        val keyL = m(idx2)
        val gtMask = (keyL - keyI) >> 63
        val swapMask = ~(ascMask ^ gtMask)
        val tm = (keyI ^ keyL) & swapMask
        m(idx1) = keyI ^ tm
        m(idx2) = keyL ^ tm
        val pI = p(idx1)
        val pL = p(idx2)
        val tp = (pI ^ pL) & swapMask
        p(idx1) = pI ^ tp
        p(idx2) = pL ^ tp
        offset += 1
      }
      i += j * 2
    }
  }
}
