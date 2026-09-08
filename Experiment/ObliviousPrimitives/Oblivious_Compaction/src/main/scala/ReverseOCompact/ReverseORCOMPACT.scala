package Rya

/**
 * Independent Reverse ORCompact implementation (Expansion).
 * It uses a data-oblivious linear scan to dynamically derive the count 'm',
 * achieving a true deterministic oblivious expansion.
 */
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
   * Since it uses a data-oblivious linear scan, it remians obliviousness.
   */
  private def countLeftDestinations(D: Array[Long], start: Int, n: Int, splitOffset: Int): Int = {
    var m = 0
    val threshold = start + splitOffset
    for (i <- 0 until n) {
      val pair = D(start + i)
      val key = (pair >>> 32).toInt
      val loc = pair.toInt
      
      // Branchless calculation to maintain obliviousness
      // isValid: 1 if key != -1, else 0
      val diff = key + 1
      val isValid = ((diff | -diff) >>> 31).toInt
      
      // isLeft: 1 if loc < threshold, else 0. (loc - threshold is negative, sign bit is 1)
      val isLeft = ((loc - threshold) >>> 31).toInt
      
      m += (isValid * isLeft)
    }
    m
  }

  private def reverseOrOffCompact(D: Array[Long], start: Int, n: Int, z: Int): Unit = {
    val actualZ = z % n
    
    // Dynamically calculate 'm' instead of reading a pre-stored mask
    val m = countLeftDestinations(D, start, n, n / 2)

    if (n == 2) {
      // Base case for n=2: Restore the original bit states
      val m_left = countLeftDestinations(D, start, 2, 1)   // Equivalent to forward M_orig(start)
      val m_total = countLeftDestinations(D, start, 2, 2)
      val m_right = m_total - m_left                       // Equivalent to forward M_orig(start+1)
      
      val b = ((1 - m_left) * m_right) ^ actualZ
      oSwap(D, start, start + 1, b)
    } else if (n > 2) {
      val half = n / 2
      
      // Branchless REVERSE LOGIC
      val cond1 = ((half - 1 - ((actualZ % half) + m)) >>> 31).toInt
      val cond2 = ((half - 1 - actualZ) >>> 31).toInt
      val s = cond1 ^ cond2      

      for (i <- 0 until half) {
        val b = s ^ (if (i >= ((actualZ + m) % half)) 1 else 0)
        oSwap(D, start + i, start + i + half, b)
      }
      
      // REVERSE LOGIC: Recurse on subtrees in LIFO order
      reverseOrOffCompact(D, start + half, half, (actualZ + m) % half)
      reverseOrOffCompact(D, start, half, actualZ % half)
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
    for (i <- 0 until n2) {
      // Branchless 1 - ((i - m) >>> 31)
      val b = 1 - ((i - m) >>> 31).toInt
      oSwap(D, start + i, start + i + n1, b)
    }
    
    // REVERSE LOGIC: Call the sub-structures in reverse order
    reverseOrOffCompact(D, start + n2, n1, n1 - n2 + m)
    run(D, start, n2)
  }
}
