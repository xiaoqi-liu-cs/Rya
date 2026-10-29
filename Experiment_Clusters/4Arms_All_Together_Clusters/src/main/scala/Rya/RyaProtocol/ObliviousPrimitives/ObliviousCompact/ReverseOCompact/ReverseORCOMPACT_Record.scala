package Rya

/**
 * Record-carrying copy of ReverseORCOMPACT (copied 2026-10-28 from this folder's ReverseORCOMPACT.scala).
 * Used by OALLOC and OALLOCSampling (Alg. 5 L24).
 *
 * The only difference: every oSwap on D also swaps the record references at the same two slots, so a
 * record follows its packed entry. The swap schedule, the swap bits and the recursion order are exactly
 * those of ReverseORCOMPACT.
 * The record swap has no branch on the swap bit b (the JVM has no CMOV for references, and the
 * `if (b == 1)` of ORCOMPACT_Record / BitonicSort_Record is a secret-dependent branch unless C2 happens to
 * emit a CMOV): the two references are put in a 2-slot array and read back at indices b and 1 - b, two
 * addresses 4 bytes apart in one cache line. Both slots are written unconditionally.
 *
 * Input contract (same as ReverseORCOMPACT):
 *   D(i) = (payload << 32) | loc. payload == -1 marks an empty slot (the sign bit of D(i) is set).
 *   The valid entries form a prefix of [start, start + n), in strictly increasing loc order,
 *   with every loc in [start, start + n), i.e. D is the output of an order-preserving compaction.
 * On return every valid entry (and its record) sits at index loc; the empty slots fill the rest.
 */
object ReverseORCOMPACT_Record {

  // Branchless swap of D; the record references follow with the same swap bit, selected through `pair`
  // (a 2-slot scratch array owned by one run() call).
  @inline def oSwap(D: Array[Long], records: Array[Array[Byte]], pair: Array[Array[Byte]], i: Int, j: Int, b: Int): Unit = {
    val mask = -(b.toLong)
    val temp = D(i) ^ D(j)
    D(i) ^= (temp & mask)
    D(j) ^= (temp & mask)

    pair(0) = records(i)
    pair(1) = records(j)
    records(i) = pair(b)
    records(j) = pair(1 - b)
  }

  /**
   * Obliviously counts how many valid items in the current range [start, start + n)
   * were originally destined for the "left" side (index < threshold).
   * Identical to ReverseORCOMPACT.countLeftDestinations (it reads D only).
   */
  private def countLeftDestinations(D: Array[Long], start: Int, n: Int, splitOffset: Int): Int = {
    var m = 0
    val threshold = start + splitOffset
    var i = 0
    while (i < n) {
      val pair = D(start + i)
      // isValid: 1 if payload != -1 (sign bit of the packed Long is 0)
      val isValid = ((~pair) >>> 63).toInt
      // isLeft: 1 if loc < threshold
      val loc = pair.toInt
      val isLeft = ((loc - threshold) >>> 31).toInt
      m += (isValid & isLeft)
      i += 1
    }
    m
  }

  // `n` is always a power of two here (see ReverseORCOMPACT).
  private def reverseOrOffCompact(D: Array[Long], records: Array[Array[Byte]], pair: Array[Array[Byte]], start: Int, n: Int, z: Int): Unit = {
    if ((n & (n - 1)) != 0) {
      throw new IllegalArgumentException(s"reverseOrOffCompact requires a power-of-two size, got $n")
    }
    val actualZ = z & (n - 1)

    if (n == 2) {
      // Base case for n=2: restore the original bit states from one read of the two slots.
      val p0 = D(start)
      val p1 = D(start + 1)

      val valid0 = ((~p0) >>> 63).toInt
      val valid1 = ((~p1) >>> 63).toInt
      val loc0 = p0.toInt
      val loc1 = p1.toInt

      // m_left  : valid items with loc <  start + 1
      val mLeft = (valid0 & ((loc0 - (start + 1)) >>> 31).toInt) +
                  (valid1 & ((loc1 - (start + 1)) >>> 31).toInt)
      // m_total : valid items with loc <  start + 2
      val mTotal = (valid0 & ((loc0 - (start + 2)) >>> 31).toInt) +
                   (valid1 & ((loc1 - (start + 2)) >>> 31).toInt)
      val mRight = mTotal - mLeft

      val b = ((1 - mLeft) * mRight) ^ actualZ
      oSwap(D, records, pair, start, start + 1, b)
    } else if (n > 2) {
      val half = n >> 1
      val halfMask = half - 1

      val m = countLeftDestinations(D, start, n, half)

      // Branchless REVERSE LOGIC
      val cond1 = ((half - 1 - ((actualZ & halfMask) + m)) >>> 31).toInt
      val cond2 = ((half - 1 - actualZ) >>> 31).toInt
      val s = cond1 ^ cond2

      val rotate = (actualZ + m) & halfMask

      var i = 0
      while (i < half) {
        // (i >= rotate) as arithmetic instead of a branch on a data-derived threshold
        val ge = ((rotate - 1 - i) >>> 31).toInt
        val b = s ^ ge
        oSwap(D, records, pair, start + i, start + i + half, b)
        i += 1
      }

      // REVERSE LOGIC: recurse on subtrees in LIFO order
      reverseOrOffCompact(D, records, pair, start + half, half, rotate)
      reverseOrOffCompact(D, records, pair, start, half, actualZ & halfMask)
    }
  }

  def run(D: Array[Long], records: Array[Array[Byte]], start: Int, n: Int): Unit =
    runWith(D, records, new Array[Array[Byte]](2), start, n)

  private def runWith(D: Array[Long], records: Array[Array[Byte]], pair: Array[Array[Byte]], start: Int, n: Int): Unit = {
    if (n <= 1) return
    var n1 = 1
    while (n1 * 2 <= n) n1 *= 2
    val n2 = n - n1

    if (n2 == 0) {
      reverseOrOffCompact(D, records, pair, start, n, 0)
      return
    }

    val m = countLeftDestinations(D, start, n, n2)

    // REVERSE LOGIC: cross-swaps are moved to the top
    var i = 0
    while (i < n2) {
      val b = 1 - ((i - m) >>> 31).toInt
      oSwap(D, records, pair, start + i, start + i + n1, b)
      i += 1
    }

    // REVERSE LOGIC: call the sub-structures in reverse order
    reverseOrOffCompact(D, records, pair, start + n2, n1, n1 - n2 + m)
    runWith(D, records, pair, start, n2)
  }
}
