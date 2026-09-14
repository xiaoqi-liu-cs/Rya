package Opaque

/**
 * Opaque's intra-machine oblivious sorting, WITH VISUALIZATION.
 * STRICTLY FOLLOWS OPAQUE (NSDI'17) Sec. 5.1.1.
 *
 * Paper statement:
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
 * THE THREE MODES  (-DOPAQUE_LOCAL_SORT)
 *     1. "QuickSortWhole" - Sec. 5.1.1 first branch. The whole column fits inside the oblivious
 *        memory (OM), so ONE quicksort does it.
 *     2. "IntraSort"      - Sec. 5.1.1 second branch. The column does NOT fit in the OM, so it is
 *        cut into OM-sized blocks, each block is quicksorted inside the OM, and a bitonic sorting
 *        network is run OVER THE BLOCKS. Each comparator loads two blocks, merges them in one scan,
 *        and splits them back. Cost n*log2(k)*(log2(k)+1)/2 for k blocks. k = 1 degenerates to
 *        QuickSortWhole. Driven by OM_SIZE_RECORDS 
 *     3. "OsortWhole"     - Assume the memory access patterns can be observed inside the OM, fit
 * 	      the whole column into the OM/EPC, run OSORT(bitonic sort).
 *
 * Note on the name "IntraSort": Sec. 5.1.1's title ("Intra-machine oblivious sorting")
 */
object INTRASORT {

  final val QUICKSORT_WHOLE = "quicksortwhole"
  final val INTRA_SORT = "intrasort"
  final val OSORT_WHOLE = "osortwhole"

  /** Branch selector; older spellings stay accepted so existing configs keep working. */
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
   * OM_SIZE_RECORDS: the size of the oblivious memory (Opaque Sec. 3.2), counted in RECORDS.
   * THE ONLY KNOB. 0 = the OM holds a whole column, so IntraSort degenerates to QuickSortWhole.
   * A comparator holds TWO blocks at once (Sec. 5.1.1), so one block is OM_SIZE_RECORDS / 2.
   */
  def omSizeRecords: Int = math.max(0, intProp("OM_SIZE_RECORDS", 0))

  /** Records per block: half the OM. 0 = unbounded, which selects the single-quicksort path. */
  def blockRecords: Int = if (omSizeRecords <= 1) 0 else omSizeRecords / 2

  def blockCount(columnRecords: Int): Int = {
    val b = blockRecords
    if (b <= 0 || b >= columnRecords) 1
    else { var k = 1; while (k.toLong * b.toLong < columnRecords.toLong) k <<= 1; k }
  }

  def describe(columnRecords: Int): String = mode match {
    case INTRA_SORT =>
      val b = blockRecords
      val k = blockCount(columnRecords)
      if (k <= 1) s"IntraSort (the OM holds all $columnRecords records, degenerates to one quicksort)"
      else {
        val lg = Integer.numberOfTrailingZeros(k)
        s"IntraSort (OM_SIZE_RECORDS = $omSizeRecords -> $b rec/block, k = $k blocks, ${lg * (lg + 1) / 2} merge passes)"
      }
    case OSORT_WHOLE => "OsortWhole (Rya element-level bitonic - NOT Opaque, ablation only)"
    case _ => "QuickSortWhole (Sec. 5.1.1 first branch, the column fits in the OM)"
  }

  private def keysOf(meta: Array[Long]): String =
    meta.map { m =>
      val k = (m >> 32).toInt
      if (k == COLUMNSORT.DUMMY_KEY) "+inf" else if (k == COLUMNSORT.NEG_INF_KEY) "-inf" else k.toString
    }.mkString(" ")

  // ===============================================================================================
  def sort(meta: Array[Long], records: Array[Array[String]], verbose: Boolean = false): Unit = mode match {
    case INTRA_SORT  => intraSort(meta, records, blockRecords, verbose)
    case OSORT_WHOLE => osortWhole(meta, records, verbose)
    case _           => quickSortWhole(meta, records, verbose)
  }

  // ===============================================================================================
  // Mode 1: QuickSortWhole  -  Sec. 5.1.1 first branch.
  // ===============================================================================================
  private def quickSortWhole(meta: Array[Long], records: Array[Array[String]], verbose: Boolean): Unit = {
    val n = meta.length
    if (n <= 1) return
    if (verbose) {
      println("      [QuickSortWhole] the whole column is loaded into the OM and quicksorted.")
      println(s"      before: ${keysOf(meta)}")
    }
    java.util.Arrays.sort(meta)
    val gathered = new Array[Array[String]](n)
    var i = 0
    while (i < n) { gathered(i) = records((meta(i) & 0xFFFFFFFFL).toInt); i += 1 }
    System.arraycopy(gathered, 0, records, 0, n)
    if (verbose) println(s"      after : ${keysOf(meta)}")
  }

  // ===============================================================================================
  // Mode 2: IntraSort  -  Sec. 5.1.1 second branch.
  //   1. cut the column into k blocks (k a power of two so the bitonic network is well formed);
  //   2. move each block into the OM and quicksort it;
  //   3. run a bitonic network over the blocks, each comparator merging two sorted blocks in one
  //      scan and splitting them back into a low half and a high half.
  // ===============================================================================================
  private def intraSort(meta: Array[Long], records: Array[Array[String]], reqBlock: Int, verbose: Boolean): Unit = {
    val n = meta.length
    if (n <= 1) return
    if (reqBlock <= 0 || reqBlock >= n) { quickSortWhole(meta, records, verbose); return }

    var k = 1
    while (k.toLong * reqBlock.toLong < n.toLong) k <<= 1
    if (k <= 1) { quickSortWhole(meta, records, verbose); return }
    val b = (n + k - 1) / k
    val total = k * b

    if (verbose) {
      println(s"      [IntraSort] the column does not fit in the OM.")
      println(s"        n = $n records, block = $b records, k = $k blocks, padded to $total")
      if (b < reqBlock)
        println(s"        (the OM holds ${2 * reqBlock} records so a block may be $reqBlock, but a bitonic network needs a\n" +
                s"         POWER-OF-TWO block count: k was rounded up from ${(n + reqBlock - 1) / reqBlock} to $k, and the block is then\n" +
                s"         re-derived as ceil(n/k) = $b. That pads to $total slots instead of ${k * reqBlock}. The requested\n" +
                s"         block size is an UPPER BOUND; the effective one is never larger.)")
      println(s"        before: ${keysOf(meta)}")
    }

    val m = java.util.Arrays.copyOf(meta, total)
    val r = java.util.Arrays.copyOf(records, total)
    var i = n
    // Long.MaxValue is above every real entry (including a +inf dummy), so the pad sorts to the end.
    while (i < total) { m(i) = Long.MaxValue; r(i) = null; i += 1 }
    i = 0
    while (i < total) { m(i) = (m(i) & 0xFFFFFFFF00000000L) | i.toLong; i += 1 }

    // ---- step 1: quicksort each block inside the OM ----------------------------------------------
    val blockBuf = new Array[Array[String]](b)
    var blk = 0
    while (blk < k) {
      val lo = blk * b
      java.util.Arrays.sort(m, lo, lo + b)
      var j = 0
      while (j < b) { blockBuf(j) = r((m(lo + j) & 0xFFFFFFFFL).toInt); j += 1 }
      System.arraycopy(blockBuf, 0, r, lo, b)
      if (verbose) println(f"        block $blk%d quicksorted in OM: ${keysOf(m.slice(lo, lo + b))}")
      blk += 1
    }

    // ---- step 2: bitonic network over the blocks -------------------------------------------------
    val mergeMeta = new Array[Long](2 * b)
    val mergeRecs = new Array[Array[String]](2 * b)
    var comparators = 0

    def mergeSplit(bi: Int, bj: Int, ascending: Boolean): Unit = {
      val lo = bi * b
      val hi = bj * b
      var p = lo; var q = hi; var t = 0
      val pEnd = lo + b; val qEnd = hi + b
      while (t < 2 * b) {
        val takeP = p < pEnd && (q >= qEnd || m(p) <= m(q))
        if (takeP) { mergeMeta(t) = m(p); mergeRecs(t) = r(p); p += 1 }
        else       { mergeMeta(t) = m(q); mergeRecs(t) = r(q); q += 1 }
        t += 1
      }
      val dstLow = if (ascending) lo else hi
      val dstHigh = if (ascending) hi else lo
      System.arraycopy(mergeMeta, 0, m, dstLow, b);  System.arraycopy(mergeRecs, 0, r, dstLow, b)
      System.arraycopy(mergeMeta, b, m, dstHigh, b); System.arraycopy(mergeRecs, b, r, dstHigh, b)
      comparators += 1
      if (verbose) {
        val dir = if (ascending) "ASC " else "DESC"
        println(f"        comparator($bi%d,$bj%d) $dir  ->  block$bi%d: ${keysOf(m.slice(lo, lo + b))}%-24s block$bj%d: ${keysOf(m.slice(hi, hi + b))}")
      }
    }

    if (verbose) println(s"        bitonic network over the $k blocks:")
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

    System.arraycopy(m, 0, meta, 0, n)
    System.arraycopy(r, 0, records, 0, n)
    if (verbose) {
      println(s"        $comparators comparators, each a single scan over 2 x $b records")
      println(s"        after : ${keysOf(meta)}")
    }
  }

  // ===============================================================================================
  // Mode 3: OsortWhole  -  Assume the memory access patterns can be observed inside the OM, fit
  // 	      the whole column into the OM/EPC, run OSORT(bitonic sort).
  // Rya's BitonicSort_Record derives its compare mask as (metaL - metaI) >> 63, which is only valid
  // while every packed meta is NON-NEGATIVE.
  // ===============================================================================================
  private def osortWhole(meta: Array[Long], records: Array[Array[String]], verbose: Boolean): Unit = {
    val n = meta.length
    if (n <= 1) return
    if (verbose) {
      println("      [OsortWhole] Assume the memory access patterns can be observed inside the OM, fit the whole column into the OM/EPC, run OSORT(bitonic sort) (ablation; Opaque does not do this).")
      println(s"      before: ${keysOf(meta)}")
    }
    val BIAS = Int.MinValue.toLong
    var i = 0
    while (i < n) { meta(i) = ((meta(i) >> 32) - BIAS) << 31; i += 1 }
    OSORT_Record.runOSORT(meta, records)
    i = 0
    while (i < n) {
      val key = ((meta(i) >>> 31) + BIAS).toInt
      meta(i) = (key.toLong << 32) | i.toLong
      i += 1
    }
    if (verbose) println(s"      after : ${keysOf(meta)}")
  }
}
