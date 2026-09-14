package Opaque

/**
 * Opaque's intra-machine oblivious sorting.
 * STRICTLY FOLLOWS OPAQUE (NSDI'17) Sec. 5.1.1.
 *
 * Paper statement, quoted in full because both branches are implemented here:
 *   "Denote by OM, the oblivious memory available for query processing, as discussed in Sec. 3.2.
 *    In the worst case, this is only a part of the registers. If the total size of the data to be
 *    sorted on a single machine fits inside the OM, then it is possible to load everything into the
 *    OM, sort using quicksort, then re-encrypt and write out the result. If the data cannot fit
 *    inside the OM, Opaque will first partition the data into blocks. Each block is moved into the
 *    OM and sorted using quicksort. We then run a sorting network called bitonic sort over the
 *    blocks, treating each one as an abstract element in the network. Each comparator operation
 *    loads two blocks into the enclave, decrypts, merges, and re-encrypts the blocks. The merge
 *    operation only requires a single scan over the blocks."
 *
 * Modes, selected with -DOPAQUE_LOCAL_SORT. 
 *   QuickSortWhole - Sec. 5.1.1, "sort using quickSort". One column is assumed to fit in the OM. Default, cheapest, most favourable to Opaque.
 *   IntraSort      - Sec. 5.1.1, "bitonicSort over the quickSort blocks". Cut the column into OM-sized blocks, quicksort each, then merge
 *                    them through a bitonic network. Driven by OM_SIZE_RECORDS below.
 *   OsortWhole     - Use bitonicSort for the whole column, realize the data-oblivious without OM.
 *
 * Record encoding is COLUMNSORT's: meta = (key.toLong << 32) | slot, with slot in [0, n).
 */
object INTRASORT {

  final val QUICKSORT_WHOLE = "quicksortwhole"
  final val INTRA_SORT = "intrasort"
  final val OSORT_WHOLE = "osortwhole"

  /** Sec. 5.1.1 branch selector, with the legacy spellings accepted as aliases. */
  def mode: String = sys.props.getOrElse("OPAQUE_LOCAL_SORT", "QuickSortWhole").toLowerCase match {
    case INTRA_SORT | "bitonic" | "blockbitonic" | "block-bitonic" => INTRA_SORT
    case OSORT_WHOLE | "rya-osort" | "osort" | "ryaosort"          => OSORT_WHOLE
    case _                                                         => QUICKSORT_WHOLE
  }

  def modeLabel: String = mode match {
    case INTRA_SORT  => "IntraSort"
    case OSORT_WHOLE => "OsortWhole"
    case _           => "QuickSortWhole"
  }

  private def intProp(name: String, default: Int): Int =
    try sys.props.getOrElse(name, default.toString).toInt catch { case _: NumberFormatException => default }

  /**
   * OM_SIZE_RECORDS: the size of the oblivious memory (Opaque Sec. 3.2, "we introduce a variable
   * specifying the size of the oblivious memory"), expressed as the NUMBER OF RECORDS it holds.
   *   0  = the OM holds a whole column, so IntraSort degenerates to QuickSortWhole.
   *   n  = a comparator holds two blocks at once, so one block is n / 2 records.
   * To reproduce a byte-denominated setting, divide once by hand. Opaque's Fig. 10b measures its
   * optimum at a 40 MB block, i.e. an 80 MB OM, i.e. OM_SIZE_RECORDS = 80 * 1048576 / bytesPerRecord.
   */
  def omSizeRecords: Int = math.max(0, intProp("OM_SIZE_RECORDS", 0))

  /**
   * Records per block. Sec. 5.1.1: a comparator "loads two blocks into the enclave", so a block is
   * half the OM. Returns 0 for "unbounded", which selects the single-quicksort path.
   */
  def blockRecords: Int = if (omSizeRecords <= 1) 0 else omSizeRecords / 2

  /** Number of blocks the bitonic network will run over, rounded up to a power of two. */
  def blockCount(columnRecords: Int): Int = {
    val b = blockRecords
    if (b <= 0 || b >= columnRecords) 1
    else {
      var k = 1
      while (k.toLong * b.toLong < columnRecords.toLong) k <<= 1
      k
    }
  }

  /** Human readable description of the configuration, for the run banner. */
  def describe(columnRecords: Int): String = mode match {
    case INTRA_SORT =>
      val b = blockRecords
      val k = blockCount(columnRecords)
      if (k <= 1)
        s"IntraSort (the OM holds all $columnRecords records, degenerates to a single quicksort)"
      else {
        val lg = Integer.numberOfTrailingZeros(k)
        val passes = lg * (lg + 1) / 2
        s"IntraSort (OM_SIZE_RECORDS = $omSizeRecords -> $b rec/block, k = $k blocks, $passes merge passes per sort)"
      }
    case OSORT_WHOLE => "OsortWhole (Rya element-level bitonic OSORT_Record - NOT Opaque, ablation only)"
    case _ => "QuickSortWhole (Sec. 5.1.1 first branch, column assumed to fit in the OM)"
  }

  // ===============================================================================================
  // Entry point
  // ===============================================================================================
  /**
   * `slotMask` marks the low bits of `meta` that INTRASORT may use as scratch to remember where a
   * record came from. COLUMNSORT packs (key << 32) | slot and leaves the default. Opaque's join and
   * aggregation stages sort on a COMPOSITE key -- Sec. 5.2.3 stage 1 carries a dummy bit and a
   * rank/edge tag that are part of the ORDER -- so they pass a narrower mask, and every bit above
   * the mask is treated as sort key and preserved.
   *
   * `packedNonNegative` says the caller's packed longs are already >= 0. Only the OsortWhole branch
   * cares: BitonicSort_Record's comparator assumes non-negative keys, and COLUMNSORT's keys include
   * NEG_INF_KEY, so that branch re-derives the key from the high word and rebuilds the slot -- which
   * would silently discard a caller's flag bits. A caller that is already non-negative hands its
   * packed longs to the network untouched and every bit survives.
   */
  def sort(meta: Array[Long], records: Array[Array[String]],
           slotMask: Long = 0xFFFFFFFFL, packedNonNegative: Boolean = false): Unit = mode match {
    case INTRA_SORT  => blockBitonic(meta, records, blockRecords, slotMask)
    case OSORT_WHOLE => if (packedNonNegative) OSORT_Record.runOSORT(meta, records)
                        else osortWhole(meta, records)
    case _           => quicksortWhole(meta, records, slotMask)
  }

  // ===============================================================================================
  // Sec. 5.1.1, first branch: the column fits in the OM, so one quicksort does it.
  // ===============================================================================================
  private def quicksortWhole(meta: Array[Long], records: Array[Array[String]],
                             slotMask: Long = 0xFFFFFFFFL): Unit = {
    val n = meta.length
    if (n <= 1) return
    // The slot field still holds each item's pre-sort index, so one gather restores the pairing.
    java.util.Arrays.sort(meta)
    val gathered = new Array[Array[String]](n)
    var i = 0
    while (i < n) {
      gathered(i) = records((meta(i) & slotMask).toInt)
      i += 1
    }
    System.arraycopy(gathered, 0, records, 0, n)
  }

  // ===============================================================================================
  // Sec. 5.1.1, second branch: the column does NOT fit in the OM.
  //   1. cut the column into k blocks of b records, k rounded up to a power of two so the bitonic
  //      network is well formed;
  //   2. move each block into the OM and quicksort it;
  //   3. run a bitonic sorting network over the blocks, each comparator being a single-scan merge
  //      of two sorted blocks followed by a split back into a low half and a high half.
  // ===============================================================================================
  private def blockBitonic(meta: Array[Long], records: Array[Array[String]], reqBlock: Int,
                           slotMask: Long = 0xFFFFFFFFL): Unit = {
    val n = meta.length
    if (n <= 1) return
    if (reqBlock <= 0 || reqBlock >= n) { quicksortWhole(meta, records, slotMask); return }

    // --- geometry -------------------------------------------------------------------------------
    var k = 1
    while (k.toLong * reqBlock.toLong < n.toLong) k <<= 1
    if (k <= 1) { quicksortWhole(meta, records, slotMask); return }
    val b = (n + k - 1) / k       // records per block, k*b >= n
    val total = k * b

    // Pad the tail to k*b with +infinity. Long.MaxValue is strictly greater than every real entry,
    // including a padding dummy (key = Int.MaxValue, slot < 2^31), so the filler always sorts to the
    // very end and positions [0, n) end up holding exactly the n real entries.
    val m = java.util.Arrays.copyOf(meta, total)
    val r = java.util.Arrays.copyOf(records, total)
    var i = n
    while (i < total) { m(i) = Long.MaxValue; r(i) = null; i += 1 }

    // Restamp the slot field with the current position so that the per-block gather below is a
    // permutation within the block rather than within the whole column.
    i = 0
    while (i < total) { m(i) = (m(i) & ~slotMask) | i.toLong; i += 1 }

    // --- step 1: quicksort each block inside the OM ----------------------------------------------
    val blockBuf = new Array[Array[String]](b)
    var blk = 0
    while (blk < k) {
      val lo = blk * b
      java.util.Arrays.sort(m, lo, lo + b)
      var j = 0
      while (j < b) {
        blockBuf(j) = r((m(lo + j) & slotMask).toInt)
        j += 1
      }
      System.arraycopy(blockBuf, 0, r, lo, b)
      blk += 1
    }

    // --- step 2: bitonic network over the blocks --------------------------------------------------
    // The OM holds exactly the two blocks a comparator is working on.
    val mergeMeta = new Array[Long](2 * b)
    val mergeRecs = new Array[Array[String]](2 * b)

    // One comparator: merge blocks bi and bj (both already sorted) in a single scan, then write the
    // low half and the high half back. Ascending gives bi the low half, descending gives it the high
    // half. Both blocks stay sorted, which is the invariant the network needs.
    def mergeSplit(bi: Int, bj: Int, ascending: Boolean): Unit = {
      val lo = bi * b
      val hi = bj * b
      var p = lo
      var q = hi
      val pEnd = lo + b
      val qEnd = hi + b
      var t = 0
      while (t < 2 * b) {
        val takeP = p < pEnd && (q >= qEnd || m(p) <= m(q))
        if (takeP) { mergeMeta(t) = m(p); mergeRecs(t) = r(p); p += 1 }
        else       { mergeMeta(t) = m(q); mergeRecs(t) = r(q); q += 1 }
        t += 1
      }
      val dstLow = if (ascending) lo else hi
      val dstHigh = if (ascending) hi else lo
      System.arraycopy(mergeMeta, 0, m, dstLow, b)
      System.arraycopy(mergeRecs, 0, r, dstLow, b)
      System.arraycopy(mergeMeta, b, m, dstHigh, b)
      System.arraycopy(mergeRecs, b, r, dstHigh, b)
    }

    var size = 2
    while (size <= k) {
      var stride = size >> 1
      while (stride >= 1) {
        var idx = 0
        while (idx < k) {
          val partner = idx ^ stride
          if (partner > idx) mergeSplit(idx, partner, (idx & size) == 0)
          idx += 1
        }
        stride >>= 1
      }
      size <<= 1
    }

    // --- write back the first n entries; the +infinity filler occupies the tail -------------------
    System.arraycopy(m, 0, meta, 0, n)
    System.arraycopy(r, 0, records, 0, n)
  }

  // ===============================================================================================
  // Ablation mode only, NOT part of Opaque. Delegates to Rya's element-level bitonic sort.
  // Use bitonicSort for the whole column, realize the data-oblivious without OM.
  // ===============================================================================================
  private def osortWhole(meta: Array[Long], records: Array[Array[String]]): Unit = {
    val n = meta.length
    if (n <= 1) return
    val BIAS = Int.MinValue.toLong
    // key - Int.MinValue lands in [0, 2^32), so shifting left by 31 stays below 2^63: non-negative.
    var i = 0
    while (i < n) {
      meta(i) = ((meta(i) >> 32) - BIAS) << 31
      i += 1
    }
    OSORT_Record.runOSORT(meta, records)
    i = 0
    while (i < n) {
      val key = ((meta(i) >>> 31) + BIAS).toInt
      meta(i) = (key.toLong << 32) | i.toLong
      i += 1
    }
  }
}
