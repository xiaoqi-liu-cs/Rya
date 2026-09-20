package Rya

// ===============================================================================================
// Bitonic Sort for a packed Long meta PLUS a String value that breaks meta ties, with the record
// bytes permuted alongside. Used by the Median job when the value column does not fit the 31-bit
// ord() field of meta, i.e. when -DVALUE_STRING=true.
//
// Why a third array instead of packing the value into meta, as the numeric path does:
//   meta is [key:32][isDummy:1][ord(value):31]. A string column has no order-preserving encoding
//   into 31 bits: 31 bits hold under 4 bytes of prefix, and on the Enron Message-ID column 4 bytes
//   separate only 8052 of the 60459 distinct values. The value is therefore carried beside the
//   record and compared in full.
//
// Why not String.compareTo:
//   compareTo returns at the FIRST differing character, so the number of characters it reads - and
//   the cache lines it touches - depends on the two values. Inside the sort that leaks, for every
//   compare-exchange, the position at which two values first differ. cmpFixed below always reads
//   exactly `width` characters of both strings and has no early exit, so the address
//   sequence depends only on the public width. It returns the same sign as compareTo would.
//
// Precondition, established by the caller (JobsFunctions.runMedian): every element of `values` is
// exactly `width` characters, right-padded with spaces. Space (0x20) orders below every character
// the value column can contain, so padding does not change the lexicographic order - the same
// convention FixedLengthText already uses for the record tail.
//
// One exactly typed copy, not a generic T: a generic payload erases to Object[] and the array-store
// type check on every swap made the Record sort 2.5x slower inside SGX.
// ===============================================================================================
object BitonicSort_String {

  // Cache-blocking budget for ONE block, in KB (-DBITONIC_BLOCK_KB, 0 disables). Identical rule to
  // BitonicSort_Record, but an element here is 16 B (Long meta + two compressed-oop refs) instead
  // of 12 B, so the same KB budget yields a smaller stride.
  private val BLOCK_STRIDE: Int = {
    val kb =
      try sys.props.getOrElse("BITONIC_BLOCK_KB", "64").toInt
      catch { case _: NumberFormatException => 64 }
    val budget = kb.toLong * 1024L
    val bytesPerElement = 16L
    if (budget < 2L * bytesPerElement) 0
    else {
      val MAX_STRIDE = 1 << 26
      var s = 1
      while (s < MAX_STRIDE && 4L * s * bytesPerElement <= budget) s = s * 2
      s
    }
  }

  /**
   * Lexicographic comparison of the first `w` characters of `a` and `b`, in constant time.
   *
   * Scans from the last character down to the first and keeps the LAST non-zero difference seen,
   * which is the difference at the SMALLEST differing index - exactly what compareTo reports. Every
   * iteration reads both strings, so no branch and no loop bound depends on the contents.
   */
  @inline private def cmpFixed(a: String, b: String, w: Int): Int = {
    var diff = 0
    var t = w - 1
    while (t >= 0) {
      val d = a.charAt(t) - b.charAt(t)
      val nz = (d | -d) >> 31            // -1 iff d != 0, 0 otherwise
      diff = (d & nz) | (diff & ~nz)     // conditional move, no branch
      t -= 1
    }
    diff
  }

  def sort(meta: Array[Long], values: Array[String], records: Array[Array[Byte]], width: Int): Unit = {
    val n = meta.length
    if (n <= 1) return

    // Bitonic Sort requires N to be a power of 2
    var paddedN = 1
    while (paddedN < n) paddedN *= 2

    var paddedMeta = if (n == paddedN) meta else new Array[Long](paddedN)
    var paddedValues = if (n == paddedN) values else new Array[String](paddedN)
    var paddedRecords = if (n == paddedN) records else new Array[Array[Byte]](paddedN)

    if (n != paddedN) {
      System.arraycopy(meta, 0, paddedMeta, 0, n)
      System.arraycopy(values, 0, paddedValues, 0, n)
      System.arraycopy(records, 0, paddedRecords, 0, n)

      // Long.MaxValue sinks the power-of-two padding to the end. Its value string is never compared
      // for order against a real one (meta already separates them) but it must still be `width`
      // characters, because cmpFixed reads all of them unconditionally.
      val MAX_META = Long.MaxValue
      val padString = new String(Array.fill(width)(' '))
      val sharedDummyRecord = Array.emptyByteArray

      var i = n
      while (i < paddedN) {
        paddedMeta(i) = MAX_META
        paddedValues(i) = padString
        paddedRecords(i) = sharedDummyRecord
        i += 1
      }
    }

    // Bitonic Sort Core Logic (Iterative). Identical schedule to BitonicSort_Record: the address
    // sequence depends only on paddedN and BLOCK_STRIDE, both public.
    var k = 2
    while (k <= paddedN) {
      var j = k / 2

      // --- Phase 1: strides too large for a block to stay resident ---
      while (j > BLOCK_STRIDE) {
        sweep(paddedMeta, paddedValues, paddedRecords, 0, paddedN, j, k, width)
        j /= 2
      }

      // --- Phase 2: every remaining stride fits inside an aligned block ---
      if (j > 0) {
        val blockSize = if (paddedN < 2 * BLOCK_STRIDE) paddedN else 2 * BLOCK_STRIDE
        var blockStart = 0
        while (blockStart < paddedN) {
          val blockEnd = blockStart + blockSize
          var jj = j
          while (jj > 0) {
            sweep(paddedMeta, paddedValues, paddedRecords, blockStart, blockEnd, jj, k, width)
            jj /= 2
          }
          blockStart += blockSize
        }
      }

      k *= 2
    }

    if (n != paddedN) {
      System.arraycopy(paddedMeta, 0, meta, 0, n)
      System.arraycopy(paddedValues, 0, values, 0, n)
      System.arraycopy(paddedRecords, 0, records, 0, n)

      paddedMeta = null
      paddedValues = null
      paddedRecords = null
    }
  }

  // One compare-exchange sweep at stride j over [from, until).
  private def sweep(pMeta: Array[Long], pValues: Array[String], pRecords: Array[Array[Byte]],
                    from: Int, until: Int, j: Int, k: Int, width: Int): Unit = {
    var i = from
    while (i < until) {
      // The sort direction is derived from the loop indices i and k ONLY, both public.
      val ascMask = if ((i & k) == 0) -1L else 0L

      var offset = 0
      while (offset < j) {
        val idx1 = i + offset
        val idx2 = idx1 + j

        val metaI = pMeta(idx1)
        val metaL = pMeta(idx2)

        // --- primary: the packed word (key, isDummy); the ord field is 0 on this path -----------
        // metaGt = -1L iff metaI > metaL. Valid because the packing keeps every meta non-negative.
        val metaGt = (metaL - metaI) >> 63
        val mDiff = metaI ^ metaL
        val metaNeq = (mDiff | -mDiff) >> 63        // -1L iff metaI != metaL

        // --- secondary: the value string, always evaluated -------------------------------------
        // Computed even when the metas already differ, so the work per compare-exchange is
        // constant. Skipping it on a meta mismatch would make the cost of a comparison reveal
        // whether two slots carry the same key.
        val sDiff = cmpFixed(pValues(idx1), pValues(idx2), width)
        val sGt = ((-sDiff) >> 31).toLong           // -1L iff sDiff > 0
        val sNeq = ((sDiff | -sDiff) >> 31).toLong  // -1L iff sDiff != 0

        // Lexicographic combine: the meta decides whenever it differs, the string decides otherwise.
        val gtMask = metaGt | (~metaNeq & sGt)
        val neqMask = metaNeq | sNeq

        // swap <=> NOT (ascMask XOR gtMask), EXCEPT on ties. Ties must not swap: the payloads live
        // in other arrays, so swapping two equal elements would still permute their references.
        val swapMask = ~(ascMask ^ gtMask) & neqMask

        // 1. Primitive XOR Swap for the LONG packed MetaData
        val tempM = (metaI ^ metaL) & swapMask
        pMeta(idx1) = metaI ^ tempM
        pMeta(idx2) = metaL ^ tempM

        // 2. Reference swaps for the value and the record. Scala/JVM has no CMOV for object
        // references, so these stay branches; both slots are written unconditionally either way,
        // so the set of addresses touched does not depend on the data.
        val b = (swapMask & 1L).toInt
        val vI = pValues(idx1)
        val vL = pValues(idx2)
        pValues(idx1) = if (b == 1) vL else vI
        pValues(idx2) = if (b == 1) vI else vL

        val rI = pRecords(idx1)
        val rL = pRecords(idx2)
        pRecords(idx1) = if (b == 1) rL else rI
        pRecords(idx2) = if (b == 1) rI else rL

        offset += 1
      }
      i += j * 2
    }
  }
}
