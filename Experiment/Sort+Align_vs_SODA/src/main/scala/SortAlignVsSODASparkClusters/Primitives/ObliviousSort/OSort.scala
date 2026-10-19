package SortAlignVsSODASparkClusters

// =================================================================================================
// The OSort of BOTH arms (Sort+Align and SODA) and SODA's OMerge.
//
// OSORT_IMPL (one setting for every OSort of every arm, so the arms differ only in their algorithm):
//   "padded"     Rya's bitonic sorts, unchanged (BitonicSort, BitonicSort_KeyCounterPair,
//                BitonicSortPair): the input is padded to the next power of two (= Rya_Jobs' OSORT with
//                OSORT_ALGO=bitonic). Cache blocking by BITONIC_BLOCK_KB.
//   "recursive"  bitonic sort on arbitrary sizes, "in a recursive manner (not just powers of two)" (SODA
//                paper, Sec. 4.1); an element-level port of the authors' SortHelper (flare, branch
//                oblivious_soda, enclave/src/op/mod.rs: bitonic_sort_arbitrary / bitonic_merge_arbitrary):
//                  sort(lo, n, dir):  m = n / 2; sort(lo, m, !dir); sort(lo + m, n - m, dir); merge(lo, n, dir)
//                  merge(lo, n, dir): m = n.next_power_of_two() >> 1 (the largest power of two < n);
//                                     compare-exchange (i, i + m) for i in [lo, lo + n - m);
//                                     merge(lo, m, dir); merge(lo + m, n - m, dir)
//                On a power-of-two size both are the same comparator network.
//
// OMerge (SODA, Sec. 4.1: "If we concatenate the input sorted sequences into one, we can view each
// sub-sequence as already sorted by recursive small bitonic sort, and then only need to apply the
// remaining steps"): SortHelper::new_with. The sort recursion splits at the middle run boundary
// (dist[(l_idx + r_idx) / 2]) instead of n / 2, and a range that is one input run (ascending) is only
// reversed when the descending order is required. Rya has no merge, so OMerge is the same in both
// settings.
//
// SortHelper moves cache-sized blocks and orders inside a block with a non-oblivious sort under its
// oblivious-memory assumption; here every element is one slot of the network.
// Oblivious: which pairs are compared depends only on n and on the run lengths (public); every
// compare-exchange is a branchless masked swap. A power-of-two merge (compare (i, i + m), then merge
// both halves) is the stride sequence m, m/2, ..., 1; once the range fits in MERGE_BLOCK elements its
// strides run as loops instead of recursive calls: the same compare-exchanges, in an order the
// recursion also allows (the two halves are independent after the first stride).
// Precondition: every key is non-negative (records, positions and Long.MaxValue padding all are), so
// the sign of (y - x) is the predicate x > y.
// =================================================================================================
object OSort {

  // -DOSORT_IMPL=padded|recursive, read like Rya's OSORT_ALGO.
  def recursive: Boolean = sys.props.getOrElse("OSORT_IMPL", "padded").trim.equalsIgnoreCase("recursive")

  def sort(a: Array[Long]): Unit = if (recursive) sortL(a, 0, a.length, asc = true) else BitonicSort_KeyCounterPair.sort(a)
  def sort(a: Array[Int]): Unit = if (recursive) sortI(a, 0, a.length, asc = true) else BitonicSort.sort(a)
  // The payload moves with its key (padded: padding slots carry payload EMPTY = -1).
  def sortPair(k: Array[Long], p: Array[Long]): Unit = {
    require(k.length == p.length, "OSort.sortPair: key and payload arrays differ in length")
    if (recursive) sortP(k, p, 0, k.length, asc = true) else BitonicSortPair.sort(k, p)
  }

  // OMerge of the ascending runs [ends(t-1), ends(t)), with ends(0) = 0 and ends.last = a.length.
  def merge(a: Array[Long], ends: Array[Int]): Unit = {
    require(ends.head == 0 && ends.last == a.length, "OMerge: run boundaries must cover the array")
    omergeL(a, ends, 0, ends.length - 1, asc = true)
  }

  private final val MERGE_BLOCK = 1 << 14

  // n.next_power_of_two() >> 1 for n >= 2: the largest power of two strictly below n.
  @inline private def below(n: Int): Int = Integer.highestOneBit(n - 1)

  // ============================================== Long ==============================================
  private def sortL(a: Array[Long], lo: Int, n: Int, asc: Boolean): Unit =
    if (n > 1) {
      val m = n >>> 1
      sortL(a, lo, m, !asc)
      sortL(a, lo + m, n - m, asc)
      mergeL(a, lo, n, asc)
    }

  // Runs l .. r-1, i.e. the range [ends(l), ends(r)).
  private def omergeL(a: Array[Long], ends: Array[Int], l: Int, r: Int, asc: Boolean): Unit = {
    val lo = ends(l)
    val n = ends(r) - lo
    if (n > 1) {
      if (r - l > 1) {
        val mid = (l + r) / 2                      // dist[(l_idx + r_idx) / 2]
        omergeL(a, ends, l, mid, !asc)
        omergeL(a, ends, mid, r, asc)
        mergeL(a, lo, n, asc)
      } else if (!asc) reverseL(a, lo, n)         // one ascending run, descending order required
    }
  }

  private def mergeL(a: Array[Long], lo: Int, n: Int, asc: Boolean): Unit =
    if (n > 1) {
      val ascMask = if (asc) -1L else 0L
      if ((n & (n - 1)) == 0 && n <= MERGE_BLOCK) stridesL(a, lo, n, ascMask)
      else {
        val m = below(n)
        val end = lo + n - m
        var i = lo
        while (i < end) { cxL(a, i, i + m, ascMask); i += 1 }
        mergeL(a, lo, m, asc)
        mergeL(a, lo + m, n - m, asc)
      }
    }

  private def stridesL(a: Array[Long], lo: Int, n: Int, ascMask: Long): Unit = {
    var j = n >>> 1
    while (j > 0) {
      var blk = lo
      while (blk < lo + n) {
        var i = blk
        val e = blk + j
        while (i < e) { cxL(a, i, i + j, ascMask); i += 1 }
        blk += j << 1
      }
      j >>>= 1
    }
  }

  // asc: swap iff a(i) > a(j); desc: swap iff a(i) <= a(j) (equal keys swap harmlessly).
  @inline private def cxL(a: Array[Long], i: Int, j: Int, ascMask: Long): Unit = {
    val x = a(i)
    val y = a(j)
    val gt = (y - x) >> 63
    val t = (x ^ y) & ~(ascMask ^ gt)
    a(i) = x ^ t
    a(j) = y ^ t
  }

  private def reverseL(a: Array[Long], lo: Int, n: Int): Unit = {
    var i = lo
    var j = lo + n - 1
    while (i < j) { val t = a(i); a(i) = a(j); a(j) = t; i += 1; j -= 1 }
  }

  // ============================================== Int ===============================================
  private def sortI(a: Array[Int], lo: Int, n: Int, asc: Boolean): Unit =
    if (n > 1) {
      val m = n >>> 1
      sortI(a, lo, m, !asc)
      sortI(a, lo + m, n - m, asc)
      mergeI(a, lo, n, asc)
    }

  private def mergeI(a: Array[Int], lo: Int, n: Int, asc: Boolean): Unit =
    if (n > 1) {
      val ascMask = if (asc) -1 else 0
      if ((n & (n - 1)) == 0 && n <= MERGE_BLOCK) stridesI(a, lo, n, ascMask)
      else {
        val m = below(n)
        val end = lo + n - m
        var i = lo
        while (i < end) { cxI(a, i, i + m, ascMask); i += 1 }
        mergeI(a, lo, m, asc)
        mergeI(a, lo + m, n - m, asc)
      }
    }

  private def stridesI(a: Array[Int], lo: Int, n: Int, ascMask: Int): Unit = {
    var j = n >>> 1
    while (j > 0) {
      var blk = lo
      while (blk < lo + n) {
        var i = blk
        val e = blk + j
        while (i < e) { cxI(a, i, i + j, ascMask); i += 1 }
        blk += j << 1
      }
      j >>>= 1
    }
  }

  @inline private def cxI(a: Array[Int], i: Int, j: Int, ascMask: Int): Unit = {
    val x = a(i)
    val y = a(j)
    val gt = (y - x) >> 31
    val t = (x ^ y) & ~(ascMask ^ gt)
    a(i) = x ^ t
    a(j) = y ^ t
  }

  // ===================================== (Long key, Long payload) ===================================
  private def sortP(k: Array[Long], p: Array[Long], lo: Int, n: Int, asc: Boolean): Unit =
    if (n > 1) {
      val m = n >>> 1
      sortP(k, p, lo, m, !asc)
      sortP(k, p, lo + m, n - m, asc)
      mergeP(k, p, lo, n, asc)
    }

  private def mergeP(k: Array[Long], p: Array[Long], lo: Int, n: Int, asc: Boolean): Unit =
    if (n > 1) {
      val ascMask = if (asc) -1L else 0L
      if ((n & (n - 1)) == 0 && n <= MERGE_BLOCK) stridesP(k, p, lo, n, ascMask)
      else {
        val m = below(n)
        val end = lo + n - m
        var i = lo
        while (i < end) { cxP(k, p, i, i + m, ascMask); i += 1 }
        mergeP(k, p, lo, m, asc)
        mergeP(k, p, lo + m, n - m, asc)
      }
    }

  private def stridesP(k: Array[Long], p: Array[Long], lo: Int, n: Int, ascMask: Long): Unit = {
    var j = n >>> 1
    while (j > 0) {
      var blk = lo
      while (blk < lo + n) {
        var i = blk
        val e = blk + j
        while (i < e) { cxP(k, p, i, i + j, ascMask); i += 1 }
        blk += j << 1
      }
      j >>>= 1
    }
  }

  @inline private def cxP(k: Array[Long], p: Array[Long], i: Int, j: Int, ascMask: Long): Unit = {
    val x = k(i)
    val y = k(j)
    val mask = ~(ascMask ^ ((y - x) >> 63))
    val t = (x ^ y) & mask
    k(i) = x ^ t
    k(j) = y ^ t
    val px = p(i)
    val py = p(j)
    val tp = (px ^ py) & mask
    p(i) = px ^ tp
    p(j) = py ^ tp
  }
}
