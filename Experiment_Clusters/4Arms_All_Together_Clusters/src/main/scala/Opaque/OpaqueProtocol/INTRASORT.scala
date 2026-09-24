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
  // Keep the byte and String payload paths separately typed. A generic Array[T] erases to Object[];
  // that reintroduces an array-store type check into every swap/copy in a local sort. ColumnSort
  // always reaches the byte overload, so its inner loops retain Array[Array[Byte]] throughout.

  def sort(meta: Array[Long], records: Array[Array[Byte]]): Unit =
    sortBytes(meta, records, 0xFFFFFFFFL, packedNonNegative = false)

  def sort(meta: Array[Long], records: Array[Array[Byte]], slotMask: Long): Unit =
    sortBytes(meta, records, slotMask, packedNonNegative = false)

  def sort(meta: Array[Long], records: Array[Array[Byte]], packedNonNegative: Boolean): Unit =
    sortBytes(meta, records, 0xFFFFFFFFL, packedNonNegative)

  def sort(meta: Array[Long], records: Array[Array[Byte]],
           slotMask: Long, packedNonNegative: Boolean): Unit =
    sortBytes(meta, records, slotMask, packedNonNegative)

  def sort(meta: Array[Long], records: Array[Array[String]]): Unit =
    sortStrings(meta, records, 0xFFFFFFFFL, packedNonNegative = false)

  def sort(meta: Array[Long], records: Array[Array[String]], slotMask: Long): Unit =
    sortStrings(meta, records, slotMask, packedNonNegative = false)

  def sort(meta: Array[Long], records: Array[Array[String]], packedNonNegative: Boolean): Unit =
    sortStrings(meta, records, 0xFFFFFFFFL, packedNonNegative)

  def sort(meta: Array[Long], records: Array[Array[String]],
           slotMask: Long, packedNonNegative: Boolean): Unit =
    sortStrings(meta, records, slotMask, packedNonNegative)

  private def sortBytes(meta: Array[Long], records: Array[Array[Byte]],
                            slotMask: Long, packedNonNegative: Boolean): Unit = mode match {
    case INTRA_SORT  => blockBitonicBytes(meta, records, blockRecords, slotMask)
    case OSORT_WHOLE => if (packedNonNegative) OSORT_Record.runOSORT(meta, records)
                        else osortWholeBytes(meta, records)
    case _           => quicksortWholeBytes(meta, records, slotMask)
  }

  private def quicksortWholeBytes(meta: Array[Long], records: Array[Array[Byte]],
                                      slotMask: Long): Unit = {
    val n = meta.length
    if (n <= 1) return
    java.util.Arrays.sort(meta)
    val gathered = new Array[Array[Byte]](n)
    var i = 0
    while (i < n) {
      gathered(i) = records((meta(i) & slotMask).toInt)
      i += 1
    }
    System.arraycopy(gathered, 0, records, 0, n)
  }

  private def blockBitonicBytes(meta: Array[Long], records: Array[Array[Byte]], reqBlock: Int,
                                    slotMask: Long): Unit = {
    val n = meta.length
    if (n <= 1) return
    if (reqBlock <= 0 || reqBlock >= n) {
      quicksortWholeBytes(meta, records, slotMask)
      return
    }

    var k = 1
    while (k.toLong * reqBlock.toLong < n.toLong) k <<= 1
    if (k <= 1) {
      quicksortWholeBytes(meta, records, slotMask)
      return
    }
    val b = (n + k - 1) / k
    val total = k * b

    val m = java.util.Arrays.copyOf(meta, total)
    val r = new Array[Array[Byte]](total)
    System.arraycopy(records, 0, r, 0, n)
    var i = n
    while (i < total) {
      m(i) = Long.MaxValue
      r(i) = null
      i += 1
    }

    i = 0
    while (i < total) {
      m(i) = (m(i) & ~slotMask) | i.toLong
      i += 1
    }

    val blockBuf = new Array[Array[Byte]](b)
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

    val mergeMeta = new Array[Long](2 * b)
    val mergeRecs = new Array[Array[Byte]](2 * b)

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
        if (takeP) {
          mergeMeta(t) = m(p)
          mergeRecs(t) = r(p)
          p += 1
        } else {
          mergeMeta(t) = m(q)
          mergeRecs(t) = r(q)
          q += 1
        }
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

    System.arraycopy(m, 0, meta, 0, n)
    System.arraycopy(r, 0, records, 0, n)
  }

  private def osortWholeBytes(meta: Array[Long], records: Array[Array[Byte]]): Unit = {
    val n = meta.length
    if (n <= 1) return
    val BIAS = Int.MinValue.toLong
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

  private def sortStrings(meta: Array[Long], records: Array[Array[String]],
                            slotMask: Long, packedNonNegative: Boolean): Unit = mode match {
    case INTRA_SORT  => blockBitonicStrings(meta, records, blockRecords, slotMask)
    case OSORT_WHOLE => if (packedNonNegative) OSORT_Record.runOSORT(meta, records)
                        else osortWholeStrings(meta, records)
    case _           => quicksortWholeStrings(meta, records, slotMask)
  }

  private def quicksortWholeStrings(meta: Array[Long], records: Array[Array[String]],
                                      slotMask: Long): Unit = {
    val n = meta.length
    if (n <= 1) return
    java.util.Arrays.sort(meta)
    val gathered = new Array[Array[String]](n)
    var i = 0
    while (i < n) {
      gathered(i) = records((meta(i) & slotMask).toInt)
      i += 1
    }
    System.arraycopy(gathered, 0, records, 0, n)
  }

  private def blockBitonicStrings(meta: Array[Long], records: Array[Array[String]], reqBlock: Int,
                                    slotMask: Long): Unit = {
    val n = meta.length
    if (n <= 1) return
    if (reqBlock <= 0 || reqBlock >= n) {
      quicksortWholeStrings(meta, records, slotMask)
      return
    }

    var k = 1
    while (k.toLong * reqBlock.toLong < n.toLong) k <<= 1
    if (k <= 1) {
      quicksortWholeStrings(meta, records, slotMask)
      return
    }
    val b = (n + k - 1) / k
    val total = k * b

    val m = java.util.Arrays.copyOf(meta, total)
    val r = new Array[Array[String]](total)
    System.arraycopy(records, 0, r, 0, n)
    var i = n
    while (i < total) {
      m(i) = Long.MaxValue
      r(i) = null
      i += 1
    }

    i = 0
    while (i < total) {
      m(i) = (m(i) & ~slotMask) | i.toLong
      i += 1
    }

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

    val mergeMeta = new Array[Long](2 * b)
    val mergeRecs = new Array[Array[String]](2 * b)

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
        if (takeP) {
          mergeMeta(t) = m(p)
          mergeRecs(t) = r(p)
          p += 1
        } else {
          mergeMeta(t) = m(q)
          mergeRecs(t) = r(q)
          q += 1
        }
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

    System.arraycopy(m, 0, meta, 0, n)
    System.arraycopy(r, 0, records, 0, n)
  }

  private def osortWholeStrings(meta: Array[Long], records: Array[Array[String]]): Unit = {
    val n = meta.length
    if (n <= 1) return
    val BIAS = Int.MinValue.toLong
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
