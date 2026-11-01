package Rya

// =================================================================================================
// Bitonic sort on ARBITRARY sizes, selected by -DBITONIC_VERSION=recursive (OSORT_ALGO=bitonic only).
//
//   BITONIC_VERSION = "recursive" (default) this object: no padding of sizes that are not a power of two.
//   BITONIC_VERSION = "padded"    Rya's iterative bitonic sorts, unchanged: BitonicSort,
//                                 BitonicSort_KeyCounterPair, BitonicSort_Record pad the input to the next
//                                 power of two.
//
// Copied from Experiment/Sort+Align_vs_SODA (SortAlignVsSODASpark/Primitives/ObliviousSort/OSort.scala,
// OSORT_IMPL=recursive there), an element-level port of the SODA authors' SortHelper (flare, branch
// oblivious_soda, enclave/src/op/mod.rs: bitonic_sort_arbitrary / bitonic_merge_arbitrary):
//     sort(lo, n, dir):  m = n / 2; sort(lo, m, !dir); sort(lo + m, n - m, dir); merge(lo, n, dir)
//     merge(lo, n, dir): m = the largest power of two < n;
//                        compare-exchange (i, i + m) for i in [lo, lo + n - m);
//                        merge(lo, m, dir); merge(lo + m, n - m, dir)
// The Int and Long sorts are that file's sortI / sortL, unchanged. The two Record sorts (Long meta plus
// a payload reference) are added here with BitonicSort_Record's compare-exchange: equal metas never
// swap, because the payload lives in a second array and would otherwise be permuted.
//
// On a power-of-two size this is the same comparator network as the padded sort. Oblivious: which pairs
// are compared depends only on n; every compare-exchange is a branchless masked swap (the payload
// reference swap is the same two unconditional writes as in BitonicSort_Record). Once a power-of-two
// merge range fits in MERGE_BLOCK elements its strides run as loops instead of recursive calls: the same
// compare-exchanges, in an order the recursion also allows.
// Precondition (as for Rya's bitonic sorts): every key is non-negative, so the sign of (y - x) is x > y.
// =================================================================================================
object RecursiveBitonicSort {

  // -DBITONIC_VERSION=recursive|padded, read like OSORT_ALGO; unset or empty selects "recursive".
  def enabled: Boolean = {
    val v = sys.props.getOrElse("BITONIC_VERSION", "").trim
    v.isEmpty || v.equalsIgnoreCase("recursive")
  }

  def sort(a: Array[Int]): Unit = sortI(a, 0, a.length, asc = true)
  def sort(a: Array[Long]): Unit = sortL(a, 0, a.length, asc = true)
  def sort(meta: Array[Long], records: Array[Array[Byte]]): Unit = {
    require(meta.length == records.length, "RecursiveBitonicSort: meta and records differ in length")
    sortB(meta, records, 0, meta.length, asc = true)
  }
  def sort(meta: Array[Long], records: Array[Array[String]]): Unit = {
    require(meta.length == records.length, "RecursiveBitonicSort: meta and records differ in length")
    sortS(meta, records, 0, meta.length, asc = true)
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

  // ================================= (Long meta, Array[Byte] payload) ===============================
  private def sortB(m: Array[Long], r: Array[Array[Byte]], lo: Int, n: Int, asc: Boolean): Unit =
    if (n > 1) {
      val h = n >>> 1
      sortB(m, r, lo, h, !asc)
      sortB(m, r, lo + h, n - h, asc)
      mergeB(m, r, lo, n, asc)
    }

  private def mergeB(m: Array[Long], r: Array[Array[Byte]], lo: Int, n: Int, asc: Boolean): Unit =
    if (n > 1) {
      val ascMask = if (asc) -1L else 0L
      if ((n & (n - 1)) == 0 && n <= MERGE_BLOCK) stridesB(m, r, lo, n, ascMask)
      else {
        val p = below(n)
        val end = lo + n - p
        var i = lo
        while (i < end) { cxB(m, r, i, i + p, ascMask); i += 1 }
        mergeB(m, r, lo, p, asc)
        mergeB(m, r, lo + p, n - p, asc)
      }
    }

  private def stridesB(m: Array[Long], r: Array[Array[Byte]], lo: Int, n: Int, ascMask: Long): Unit = {
    var j = n >>> 1
    while (j > 0) {
      var blk = lo
      while (blk < lo + n) {
        var i = blk
        val e = blk + j
        while (i < e) { cxB(m, r, i, i + j, ascMask); i += 1 }
        blk += j << 1
      }
      j >>>= 1
    }
  }

  // BitonicSort_Record's compare-exchange: swap <=> NOT (ascMask XOR gtMask), except on ties.
  @inline private def cxB(m: Array[Long], r: Array[Array[Byte]], i: Int, j: Int, ascMask: Long): Unit = {
    val x = m(i)
    val y = m(j)
    val gt = (y - x) >> 63
    val d = x ^ y
    val neq = (d | -d) >> 63
    val swap = ~(ascMask ^ gt) & neq
    val t = d & swap
    m(i) = x ^ t
    m(j) = y ^ t
    // Both slots are written unconditionally, as in BitonicSort_Record.
    val b = (swap & 1L).toInt
    val ri = r(i)
    val rj = r(j)
    r(i) = if (b == 1) rj else ri
    r(j) = if (b == 1) ri else rj
  }

  // ================================ (Long meta, Array[String] payload) ==============================
  private def sortS(m: Array[Long], r: Array[Array[String]], lo: Int, n: Int, asc: Boolean): Unit =
    if (n > 1) {
      val h = n >>> 1
      sortS(m, r, lo, h, !asc)
      sortS(m, r, lo + h, n - h, asc)
      mergeS(m, r, lo, n, asc)
    }

  private def mergeS(m: Array[Long], r: Array[Array[String]], lo: Int, n: Int, asc: Boolean): Unit =
    if (n > 1) {
      val ascMask = if (asc) -1L else 0L
      if ((n & (n - 1)) == 0 && n <= MERGE_BLOCK) stridesS(m, r, lo, n, ascMask)
      else {
        val p = below(n)
        val end = lo + n - p
        var i = lo
        while (i < end) { cxS(m, r, i, i + p, ascMask); i += 1 }
        mergeS(m, r, lo, p, asc)
        mergeS(m, r, lo + p, n - p, asc)
      }
    }

  private def stridesS(m: Array[Long], r: Array[Array[String]], lo: Int, n: Int, ascMask: Long): Unit = {
    var j = n >>> 1
    while (j > 0) {
      var blk = lo
      while (blk < lo + n) {
        var i = blk
        val e = blk + j
        while (i < e) { cxS(m, r, i, i + j, ascMask); i += 1 }
        blk += j << 1
      }
      j >>>= 1
    }
  }

  @inline private def cxS(m: Array[Long], r: Array[Array[String]], i: Int, j: Int, ascMask: Long): Unit = {
    val x = m(i)
    val y = m(j)
    val gt = (y - x) >> 63
    val d = x ^ y
    val neq = (d | -d) >> 63
    val swap = ~(ascMask ^ gt) & neq
    val t = d & swap
    m(i) = x ^ t
    m(j) = y ^ t
    val b = (swap & 1L).toInt
    val ri = r(i)
    val rj = r(j)
    r(i) = if (b == 1) rj else ri
    r(j) = if (b == 1) ri else rj
  }
}
