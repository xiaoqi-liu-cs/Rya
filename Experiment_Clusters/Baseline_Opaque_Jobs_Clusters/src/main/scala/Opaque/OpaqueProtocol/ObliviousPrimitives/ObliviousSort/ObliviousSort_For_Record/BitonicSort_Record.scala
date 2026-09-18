package Opaque

// Bitonic Sort adapted for packed Long meta (Key + isDummy) plus an
// opaque payload (a record as Array[String], or its FixedLengthRecord bytes) permuted alongside it.
// One exactly typed copy per payload type, not a generic T: a generic payload erases to Object[], and
// the array-store type check on every swap made the sort 2.5x slower inside SGX.
// Only references move: the payload is never read, so its type does not change the access pattern.
object BitonicSort_Record {

  // Cache-blocking budget for ONE block, in KB (-DBITONIC_BLOCK_KB, 0 disables).
  //
  // For any stride j the compare-exchange pairs (x, x+j) never cross an aligned
  // 2j-element boundary, so once j <= BLOCK_STRIDE every remaining stride of the
  // current merge level stays inside one aligned block of 2 * BLOCK_STRIDE
  // elements. Those strides can then all run while the block is still hot in
  // cache, instead of re-streaming the whole array once per stride.
  //
  // The budget is in BYTES, not elements, because the three bitonic sorts carry
  // different payloads:
  //     BitonicSort                  4 B/element  (Int)
  //     BitonicSort_KeyCounterPair   8 B/element  (Long)
  //     BitonicSort_Record          12 B/element  (Long meta + compressed-oop ref)
  // An element-count knob means three different cache footprints for one
  // setting, which is exactly why STRIDE=16384 helped the Int sort (128 KB,
  // fits a 256 KB L2) and hurt the Record sort (384 KB, overflows it).
  //
  // Check the machine with `lscpu | grep -i l2` and leave headroom: the block
  // shares L2 with everything else the loop touches.
  private val BLOCK_STRIDE: Int = {
    val kb =
      try sys.props.getOrElse("BITONIC_BLOCK_KB", "64").toInt
      catch { case _: NumberFormatException => 64 }
    val budget = kb.toLong * 1024L
    val bytesPerElement = 12L
    if (budget < 2L * bytesPerElement) 0
    else {
      // Largest power-of-two stride whose block (2 * stride elements) still fits.
      // MAX_STRIDE also bounds the Int: without it an absurd budget doubles s
      // past 2^30, wraps to a negative value, and then blockSize = 2 * stride
      // stops advancing blockStart, i.e. the sort hangs instead of failing.
      // 2^26 elements is already far larger than any array we sort.
      val MAX_STRIDE = 1 << 26
      var s = 1
      while (s < MAX_STRIDE && 4L * s * bytesPerElement <= budget) s = s * 2
      s
    }
  }

  def sort(meta: Array[Long], records: Array[Array[String]]): Unit = {
    val n = meta.length
    if (n <= 1) return

    // Bitonic Sort requires N to be a power of 2
    var paddedN = 1
    while (paddedN < n) paddedN *= 2

    // If the array is already a power of 2, reuse `meta` and `records` directly!
    var paddedMeta = if (n == paddedN) meta else new Array[Long](paddedN)
    var paddedRecords = if (n == paddedN) records else new Array[Array[String]](paddedN)

    // Only copy and pad if we actually created a new expanded array.
    if (n != paddedN) {
      System.arraycopy(meta, 0, paddedMeta, 0, n)
      System.arraycopy(records, 0, paddedRecords, 0, n)

      // Use Long.MaxValue to ensure dummy elements sink to the end
      val MAX_META = Long.MaxValue
      val sharedDummyRecord = Array.empty[String]

      // Pad dummy to power of 2
      var i = n
      while (i < paddedN) {
        paddedMeta(i) = MAX_META
        paddedRecords(i) = sharedDummyRecord
        i += 1
      }
    }

    // Bitonic Sort Core Logic (Iterative)
    // k: current sequence length being merged (2, 4, 8, ... N)
    var k = 2
    while (k <= paddedN) {
      var j = k / 2

      // --- Phase 1: strides too large for a block to stay resident ---
      // One full sweep over the array per stride, as before.
      while (j > BLOCK_STRIDE) {
        sweep(paddedMeta, paddedRecords, 0, paddedN, j, k)
        j /= 2
      }

      // --- Phase 2: every remaining stride fits inside an aligned block ---
      // Walk the array once and, for each block, run strides j, j/2, ... 1 back
      // to back while the block is in cache. This is a pure reordering of
      // independent compare-exchanges: for j <= BLOCK_STRIDE no pair crosses a
      // block boundary, so blocks are mutually independent and the result is
      // bit-identical to the unblocked schedule.
      //
      // The address sequence still depends only on paddedN and BLOCK_STRIDE,
      // both public, so this remains data-oblivious.
      if (j > 0) {
        val blockSize = if (paddedN < 2 * BLOCK_STRIDE) paddedN else 2 * BLOCK_STRIDE
        var blockStart = 0
        while (blockStart < paddedN) {
          val blockEnd = blockStart + blockSize
          var jj = j
          while (jj > 0) {
            sweep(paddedMeta, paddedRecords, blockStart, blockEnd, jj, k)
            jj /= 2
          }
          blockStart += blockSize
        }
      }

      k *= 2
    }

    // Write sorted array back ONLY if a temporary array was created.
    if (n != paddedN) {
      System.arraycopy(paddedMeta, 0, meta, 0, n)
      System.arraycopy(paddedRecords, 0, records, 0, n)

      // Free Memory
      paddedMeta = null
      paddedRecords = null
    }
  }

  def sort(meta: Array[Long], records: Array[Array[Byte]]): Unit = {
    val n = meta.length
    if (n <= 1) return

    // Bitonic Sort requires N to be a power of 2
    var paddedN = 1
    while (paddedN < n) paddedN *= 2

    // If the array is already a power of 2, reuse `meta` and `records` directly!
    var paddedMeta = if (n == paddedN) meta else new Array[Long](paddedN)
    var paddedRecords = if (n == paddedN) records else new Array[Array[Byte]](paddedN)

    // Only copy and pad if we actually created a new expanded array.
    if (n != paddedN) {
      System.arraycopy(meta, 0, paddedMeta, 0, n)
      System.arraycopy(records, 0, paddedRecords, 0, n)

      // Use Long.MaxValue to ensure dummy elements sink to the end
      val MAX_META = Long.MaxValue
      val sharedDummyRecord = Array.emptyByteArray

      // Pad dummy to power of 2
      var i = n
      while (i < paddedN) {
        paddedMeta(i) = MAX_META
        paddedRecords(i) = sharedDummyRecord
        i += 1
      }
    }

    // Bitonic Sort Core Logic (Iterative)
    // k: current sequence length being merged (2, 4, 8, ... N)
    var k = 2
    while (k <= paddedN) {
      var j = k / 2

      // --- Phase 1: strides too large for a block to stay resident ---
      // One full sweep over the array per stride, as before.
      while (j > BLOCK_STRIDE) {
        sweep(paddedMeta, paddedRecords, 0, paddedN, j, k)
        j /= 2
      }

      // --- Phase 2: every remaining stride fits inside an aligned block ---
      // Walk the array once and, for each block, run strides j, j/2, ... 1 back
      // to back while the block is in cache. This is a pure reordering of
      // independent compare-exchanges: for j <= BLOCK_STRIDE no pair crosses a
      // block boundary, so blocks are mutually independent and the result is
      // bit-identical to the unblocked schedule.
      //
      // The address sequence still depends only on paddedN and BLOCK_STRIDE,
      // both public, so this remains data-oblivious.
      if (j > 0) {
        val blockSize = if (paddedN < 2 * BLOCK_STRIDE) paddedN else 2 * BLOCK_STRIDE
        var blockStart = 0
        while (blockStart < paddedN) {
          val blockEnd = blockStart + blockSize
          var jj = j
          while (jj > 0) {
            sweep(paddedMeta, paddedRecords, blockStart, blockEnd, jj, k)
            jj /= 2
          }
          blockStart += blockSize
        }
      }

      k *= 2
    }

    // Write sorted array back ONLY if a temporary array was created.
    if (n != paddedN) {
      System.arraycopy(paddedMeta, 0, meta, 0, n)
      System.arraycopy(paddedRecords, 0, records, 0, n)

      // Free Memory
      paddedMeta = null
      paddedRecords = null
    }
  }

  // One compare-exchange sweep at stride j over [from, until).
  // `from`/`until` are block-aligned, so the direction bit (i & k) is constant
  // within each 2j-run exactly as in the unblocked version.
  private def sweep(pMeta: Array[Long], pRecords: Array[Array[String]],
                    from: Int, until: Int, j: Int, k: Int): Unit = {
    // Block-Stride Linear Scan.
    // Halves the loop iterations, eliminates the if(l > i) branch,
    // and guarantees 100% sequential memory access for CPU prefetcher.
    var i = from
    while (i < until) {
      // The sort direction is derived from the loop indices i and k ONLY.
      // Both are public (they depend on the array length, never on the keys).
      val ascMask = if ((i & k) == 0) -1L else 0L

      var offset = 0
      while (offset < j) {
        val idx1 = i + offset
        val idx2 = idx1 + j

        val metaI = pMeta(idx1)
        val metaL = pMeta(idx2)

        // gtMask = -1L iff metaI > metaL. Shift by 63, NOT 31: these are Longs.
        // Valid because the [key | isDummy] packing keeps every meta
        // non-negative, so metaL - metaI cannot overflow.
        val gtMask = (metaL - metaI) >> 63

        // swap <=> NOT (ascMask XOR gtMask), EXCEPT on ties.
        // Folding equality into the swap side is free in the scalar sorts
        // (XOR-swapping equal values is a no-op) but NOT here: the payload lives
        // in a second array, so swapping two equal metas would still permute
        // their record references. Duplicate keys are the common case in OALLOC.
        val diff = metaI ^ metaL
        val neqMask = (diff | -diff) >> 63          // -1L iff metaI != metaL
        val swapMask = ~(ascMask ^ gtMask) & neqMask

        // =========================================================
        // 1. Primitive XOR Swap for the LONG packed MetaData (Key + Dummy)
        val tempM = (metaI ^ metaL) & swapMask
        pMeta(idx1) = metaI ^ tempM
        pMeta(idx2) = metaL ^ tempM

        // =========================================================
        // 2. Arr[String] Reference Swap for Records.
        // Scala/JVM has no CMOV for object references, so this stays a branch.
        // An earlier attempt replaced it with a computed destination index
        // (paddedRecords(idx1 + d) = rI), which is branchless but makes the store
        // index data-dependent: C2 can then no longer hoist the array bounds
        // checks, and in a loop that is already memory-bound the extra checks
        // cost more (~+1.5% measured) than the mispredicts they removed. Fixed
        // indices are the better trade here.
        // Both slots are written unconditionally either way, so the set of
        // addresses touched does not depend on the data.
        val b = (swapMask & 1L).toInt
        val rI = pRecords(idx1)
        val rL = pRecords(idx2)
        pRecords(idx1) = if (b == 1) rL else rI
        pRecords(idx2) = if (b == 1) rI else rL

        offset += 1
      }
      i += j * 2
    }
  }

  private def sweep(pMeta: Array[Long], pRecords: Array[Array[Byte]],
                    from: Int, until: Int, j: Int, k: Int): Unit = {
    // Block-Stride Linear Scan.
    // Halves the loop iterations, eliminates the if(l > i) branch,
    // and guarantees 100% sequential memory access for CPU prefetcher.
    var i = from
    while (i < until) {
      // The sort direction is derived from the loop indices i and k ONLY.
      // Both are public (they depend on the array length, never on the keys).
      val ascMask = if ((i & k) == 0) -1L else 0L

      var offset = 0
      while (offset < j) {
        val idx1 = i + offset
        val idx2 = idx1 + j

        val metaI = pMeta(idx1)
        val metaL = pMeta(idx2)

        // gtMask = -1L iff metaI > metaL. Shift by 63, NOT 31: these are Longs.
        // Valid because the [key | isDummy] packing keeps every meta
        // non-negative, so metaL - metaI cannot overflow.
        val gtMask = (metaL - metaI) >> 63

        // swap <=> NOT (ascMask XOR gtMask), EXCEPT on ties.
        // Folding equality into the swap side is free in the scalar sorts
        // (XOR-swapping equal values is a no-op) but NOT here: the payload lives
        // in a second array, so swapping two equal metas would still permute
        // their record references. Duplicate keys are the common case in OALLOC.
        val diff = metaI ^ metaL
        val neqMask = (diff | -diff) >> 63          // -1L iff metaI != metaL
        val swapMask = ~(ascMask ^ gtMask) & neqMask

        // =========================================================
        // 1. Primitive XOR Swap for the LONG packed MetaData (Key + Dummy)
        val tempM = (metaI ^ metaL) & swapMask
        pMeta(idx1) = metaI ^ tempM
        pMeta(idx2) = metaL ^ tempM

        // =========================================================
        // 2. Arr[String] Reference Swap for Records.
        // Scala/JVM has no CMOV for object references, so this stays a branch.
        // An earlier attempt replaced it with a computed destination index
        // (paddedRecords(idx1 + d) = rI), which is branchless but makes the store
        // index data-dependent: C2 can then no longer hoist the array bounds
        // checks, and in a loop that is already memory-bound the extra checks
        // cost more (~+1.5% measured) than the mispredicts they removed. Fixed
        // indices are the better trade here.
        // Both slots are written unconditionally either way, so the set of
        // addresses touched does not depend on the data.
        val b = (swapMask & 1L).toInt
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
