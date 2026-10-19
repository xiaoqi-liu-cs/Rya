package SortAlignVsSODASparkClusters

object ReverseORCOMPACT {

  // Branchless Oblivious Swap
  def oSwap(D: Array[Long], i: Int, j: Int, b: Int): Unit = {
    val mask = -(b.toLong)
    val temp = D(i) ^ D(j)
    D(i) ^= (temp & mask)
    D(j) ^= (temp & mask)
  }

  /**
   * Obliviously counts how many valid items in the current range [start, start + n)
   * were originally destined for the "left" side (index < threshold).
   * This is used to reconstruct the 'm' value used in the forward pass.
   */
  private def countLeftDestinations(D: Array[Long], start: Int, n: Int, splitOffset: Int): Int = {
    var m = 0
    val threshold = start + splitOffset
    var i = 0
    while (i < n) {
      val pair = D(start + i)

      // isValid: 1 if key != -1, else 0.
      // The key lives in the high 32 bits and -1 is its only negative value,
      // so "key == -1" is exactly "the packed Long is negative". Reading the
      // sign bit of `pair` directly saves the >>> 32 extraction per element.
      val isValid = ((~pair) >>> 63).toInt

      // isLeft: 1 if loc < threshold, else 0. (loc - threshold is negative, sign bit is 1)
      val loc = pair.toInt
      val isLeft = ((loc - threshold) >>> 31).toInt

      // Both operands are 0/1, so AND replaces the 3-cycle integer multiply
      // on what is a strictly serial accumulator chain.
      m += (isValid & isLeft)
      i += 1
    }
    m
  }

  // `n` is always a power of two here: `run` only ever enters this routine with
  // n == n1 (the largest power of two <= the range length). That lets every
  // `% n` / `% half` below become a single AND.
  private def reverseOrOffCompact(D: Array[Long], start: Int, n: Int, z: Int): Unit = {
    if ((n & (n - 1)) != 0) {
      throw new IllegalArgumentException(s"reverseOrOffCompact requires a power-of-two size, got $n")
    }
    val actualZ = z & (n - 1)

    if (n == 2) {
      // Base case for n=2: Restore the original bit states.
      // The previous version derived this with three separate 2-element scans
      // (the parent's `m`, then m_left, then m_total) and threw the first away.
      // Both counts come from a single read of the two slots.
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
      oSwap(D, start, start + 1, b)
    } else if (n > 2) {
      val half = n >> 1
      val halfMask = half - 1

      // Dynamically calculate 'm' instead of reading a pre-stored mask.
      // Only the n > 2 path consumes it, so it is computed here rather than
      // unconditionally at the top (the n == 2 leaves used to pay for it and
      // then discard the result).
      val m = countLeftDestinations(D, start, n, half)

      // Branchless REVERSE LOGIC
      val cond1 = ((half - 1 - ((actualZ & halfMask) + m)) >>> 31).toInt
      val cond2 = ((half - 1 - actualZ) >>> 31).toInt
      val s = cond1 ^ cond2

      // Loop-invariant: hoisted out of the swap loop, where it used to be
      // recomputed on every iteration.
      val rotate = (actualZ + m) & halfMask

      var i = 0
      while (i < half) {
        // (i >= rotate) as arithmetic instead of a branch on a secret-derived
        // threshold: rotate depends on m, which depends on the data.
        val ge = ((rotate - 1 - i) >>> 31).toInt
        val b = s ^ ge
        oSwap(D, start + i, start + i + half, b)
        i += 1
      }

      // REVERSE LOGIC: Recurse on subtrees in LIFO order
      reverseOrOffCompact(D, start + half, half, rotate)
      reverseOrOffCompact(D, start, half, actualZ & halfMask)
    }
  }

  def run(D: Array[Long], start: Int, n: Int): Unit = {
    if (n <= 1) return
    var n1 = 1
    while (n1 * 2 <= n) n1 *= 2
    val n2 = n - n1

    if (n2 == 0) {
      reverseOrOffCompact(D, start, n, 0)
      return
    }

    // Dynamically calculate 'm' for the current recursion level
    val m = countLeftDestinations(D, start, n, n2)

    // REVERSE LOGIC: Cross-swaps are moved to the top
    var i = 0
    while (i < n2) {
      // Branchless 1 - ((i - m) >>> 31)
      val b = 1 - ((i - m) >>> 31).toInt
      oSwap(D, start + i, start + i + n1, b)
      i += 1
    }

    // REVERSE LOGIC: Call the sub-structures in reverse order
    reverseOrOffCompact(D, start + n2, n1, n1 - n2 + m)
    run(D, start, n2)
  }
}
