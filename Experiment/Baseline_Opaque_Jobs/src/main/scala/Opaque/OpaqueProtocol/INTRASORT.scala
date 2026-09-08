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
 * WHY THE ALGORITHM IS SHAPED THIS WAY
 *   Inside the OM, access patterns are hidden by the platform, so any algorithm is safe there and
 *   Opaque simply uses the fastest comparison sort: quicksort, with no obliviousness tax at all.
 *   Outside the OM, access patterns are visible, so what must be data-independent is the SEQUENCE OF
 *   BLOCK LOADS AND STORES. A sorting network has exactly that property: which two blocks meet at
 *   each step is fixed by the network topology and never by the data. Bitonic is the standard
 *   practical choice. Each comparator then merges its two blocks with a single linear scan; the
 *   comparisons inside that merge ARE data-dependent, but they happen inside the OM where they
 *   cannot be observed. Cost is n * log2(k) * (log2(k) + 1) / 2 versus n * log2(n)^2 for an
 *   element-level oblivious sort, so the OM buys a factor of (log n / log k)^2.
 *
 * Modes, selected with -DOPAQUE_LOCAL_SORT. The two Opaque modes are named after the paper's own
 * words: Sec. 5.1.1 says "sort using quicksort" for the first branch and "a sorting network called
 * bitonic sort over the blocks" for the second.
 *
 *   "QuickSortWhole"  Sec. 5.1.1 first branch. The column fits in the OM, so a single quicksort suffices
 *                and memory obliviousness is delegated entirely to the OM. Cheapest, and the most
 *                favourable reading of the paper. This is the default.
 *
 *   "IntraSort"       Sec. 5.1.1 second branch. The column is cut into OM-sized blocks, each block is
 *                quicksorted, and a bitonic network is run over the blocks. Driven by OM_SIZE_MB
 *                (Sec. 3.2), optionally overridden by SORT_BLOCK_KB. With one block this degenerates
 *                exactly to "quicksort"; as the OM shrinks the block count grows and the cost
 *                approaches that of a full oblivious sorting network. The OM size is therefore the
 *                single knob that spans Opaque's whole memory model, and it is the paper's own
 *                parameter (Sec. 3.2: the OM "can range from a few kilobytes ... to as large as the
 *                entire EPC").
 *
 *   "OsortWhole"      NOT OPAQUE. Rya's element-level bitonic OSORT_Record. Provided only because it was
 *                explicitly requested for an ablation. Opaque never performs an element-level
 *                oblivious sorting network for intra-machine sorting; attributing one to it
 *                overstates its cost, so this mode must not produce a headline Opaque number. Use
 *                "IntraSort" with a small OM instead: it reaches the same cost profile while remaining
 *                the algorithm the paper actually specifies.
 *
 * The legacy spellings "quicksort", "bitonic"/"blockbitonic" and "osort"/"rya-osort" stay accepted.
 *
 * Contract: `sort` orders `meta` ascending as signed longs and permutes `records` to match, both in
 * place. The caller restamps meta's slot field afterwards.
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
   * OM_SIZE_MB: the size of the oblivious memory, Opaque Sec. 3.2 ("we introduce a variable
   * specifying the size of the oblivious memory"). 0 means the OM is assumed to hold a whole column,
   * which selects the "quicksort" behaviour even under mode "bitonic".
   */
  def omSizeMB: Int = intProp("OM_SIZE_MB", 0)

  /**
   * OM_RECORD_BYTES: how many bytes ONE in-flight record is charged against the OM. This is only an
   * accounting rate - it converts an OM size in MB into a number of records - not a second size.
   * It is stated explicitly rather than measured so that a reported OM size means the same thing
   * across runs and machines.
   */
  def omRecordBytes: Int = math.max(1, intProp("OM_RECORD_BYTES", 128))

  /**
   * SORT_BLOCK_KB: optional direct override of the block size, in KB. Opaque's own evaluation sweeps
   * this quantity (Fig. 10b, "Oblivious sort block size"). Leave it at 0 to derive the block size
   * from OM_SIZE_MB, which is the physically meaningful thing to set.
   *
   * NOTE ON THE NAME: this is deliberately NOT called BITONIC_BLOCK_KB. That property name is
   * already taken in this project by BitonicSort_Record, where it means the CACHE-BLOCKING STRIDE of
   * Rya's element-level bitonic sort - a completely different quantity that PageRank's join depends
   * on. Reusing the name would silently change PageRank's behaviour whenever this knob was set.
   */
  def sortBlockKB: Int = intProp("SORT_BLOCK_KB", 0)

  /**
   * Records per block.
   *
   * A comparator holds TWO blocks in the OM at once (Sec. 5.1.1: "loads two blocks into the
   * enclave"), so a block may occupy at most half of the OM. Returns 0 for "unbounded", which
   * selects the single-quicksort path.
   */
  def blockRecords: Int = {
    val rb = omRecordBytes.toLong
    val fromOM: Long = if (omSizeMB <= 0) 0L else (omSizeMB.toLong * 1048576L) / (2L * rb)
    val explicit: Long = if (sortBlockKB <= 0) 0L else (sortBlockKB.toLong * 1024L) / rb
    val chosen = if (explicit > 0L) explicit else fromOM
    if (chosen <= 0L) 0
    else if (chosen > Int.MaxValue.toLong) 0
    else math.max(1L, chosen).toInt
  }

  /** True when an explicit SORT_BLOCK_KB asks for more than half the declared OM. */
  def blockExceedsOM: Boolean = {
    if (sortBlockKB <= 0 || omSizeMB <= 0) false
    else 2L * sortBlockKB.toLong * 1024L > omSizeMB.toLong * 1048576L
  }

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
        s"IntraSort (OM_SIZE_MB = $omSizeMB holds the whole column, degenerates to a single quicksort)"
      else {
        val lg = Integer.numberOfTrailingZeros(k)
        val passes = lg * (lg + 1) / 2
        val kb = (b.toLong * omRecordBytes.toLong) / 1024L
        val src = if (sortBlockKB > 0) s"SORT_BLOCK_KB = $sortBlockKB" else s"OM_SIZE_MB = $omSizeMB / 2"
        val warn = if (blockExceedsOM) "  [WARNING: block exceeds half the declared OM]" else ""
        s"IntraSort ($src -> $kb KB = $b rec/block, k = $k blocks, $passes merge passes per sort)$warn"
      }
    case OSORT_WHOLE => "OsortWhole (Rya element-level bitonic OSORT_Record - NOT Opaque, ablation only)"
    case _ => "QuickSortWhole (Sec. 5.1.1 first branch, column assumed to fit in the OM)"
  }

  // ===============================================================================================
  // Entry point
  // ===============================================================================================
  def sort(meta: Array[Long], records: Array[Array[String]]): Unit = mode match {
    case INTRA_SORT  => blockBitonic(meta, records, blockRecords)
    case OSORT_WHOLE => osortWhole(meta, records)
    case _           => quicksortWhole(meta, records)
  }

  // ===============================================================================================
  // Sec. 5.1.1, first branch: the column fits in the OM, so one quicksort does it.
  // ===============================================================================================
  private def quicksortWhole(meta: Array[Long], records: Array[Array[String]]): Unit = {
    val n = meta.length
    if (n <= 1) return
    // The slot field still holds each item's pre-sort index, so one gather restores the pairing.
    java.util.Arrays.sort(meta)
    val gathered = new Array[Array[String]](n)
    var i = 0
    while (i < n) {
      gathered(i) = records((meta(i) & 0xFFFFFFFFL).toInt)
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
  private def blockBitonic(meta: Array[Long], records: Array[Array[String]], reqBlock: Int): Unit = {
    val n = meta.length
    if (n <= 1) return
    if (reqBlock <= 0 || reqBlock >= n) { quicksortWhole(meta, records); return }

    // --- geometry -------------------------------------------------------------------------------
    var k = 1
    while (k.toLong * reqBlock.toLong < n.toLong) k <<= 1
    if (k <= 1) { quicksortWhole(meta, records); return }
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
    while (i < total) { m(i) = (m(i) & 0xFFFFFFFF00000000L) | i.toLong; i += 1 }

    // --- step 1: quicksort each block inside the OM ----------------------------------------------
    val blockBuf = new Array[Array[String]](b)
    var blk = 0
    while (blk < k) {
      val lo = blk * b
      java.util.Arrays.sort(m, lo, lo + b)
      var j = 0
      while (j < b) {
        blockBuf(j) = r((m(lo + j) & 0xFFFFFFFFL).toInt)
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
  //
  // Rya's BitonicSort_Record derives its compare mask as (metaL - metaI) >> 63, which is only valid
  // while every packed meta is NON-NEGATIVE - true for Rya, whose keys are non-negative record keys.
  // COLUMNSORT's encoding is not: step 6 uses Int.MinValue for its -infinity fillers, so the packed
  // meta goes negative and the subtraction overflows. We therefore re-encode into a non-negative,
  // order-preserving 63-bit form for the duration of the call and restore afterwards. The slot field
  // is not needed here because OSORT_Record permutes `records` alongside `meta`.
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
