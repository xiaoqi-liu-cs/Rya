package Opaque

/**
 * Implementation of ORCOMPACT from "Fast Fully Oblivious Compaction and Shuffling"
 * It rearranges the items in D such that all marked items (M_i = 1) appear before all unmarked items.
 */
object ORCOMPACT_Record {

  // Branchless Oblivious Swap for both Long data and Int metadata arrays
  def oSwap(D: Array[Long], records: Array[Array[String]], M: Array[Int], i: Int, j: Int, b: Int): Unit = {
    // Branchless swap for Data array D
    val maskD = -(b.toLong)
    val tempD = D(i) ^ D(j)
    D(i) ^= (tempD & maskD)
    D(j) ^= (tempD & maskD)
    
    // Branchless swap for Metadata array M
    if (M != null) {
      val maskM = -(b.toInt)
      val tempM = M(i) ^ M(j)
      M(i) ^= (tempM & maskM)
      M(j) ^= (tempM & maskM)
    }
    
    // Branchless swap for Record Reference
    val rI = records(i)
    val rJ = records(j)
    records(i) = if (b == 1) rJ else rI
    records(j) = if (b == 1) rI else rJ
  }

  def oSwap(D: Array[Long], records: Array[Array[Byte]], M: Array[Int], i: Int, j: Int, b: Int): Unit = {
    // Branchless swap for Data array D
    val maskD = -(b.toLong)
    val tempD = D(i) ^ D(j)
    D(i) ^= (tempD & maskD)
    D(j) ^= (tempD & maskD)
    
    // Branchless swap for Metadata array M
    if (M != null) {
      val maskM = -(b.toInt)
      val tempM = M(i) ^ M(j)
      M(i) ^= (tempM & maskM)
      M(j) ^= (tempM & maskM)
    }
    
    // Branchless swap for Record Reference
    val rI = records(i)
    val rJ = records(j)
    records(i) = if (b == 1) rJ else rI
    records(j) = if (b == 1) rI else rJ
  }

  // OROFFCOMPACT(D, M, z): Compact items in D to an offset z.
  // D and M must have a power-of-two length.
  private def orOffCompact(D: Array[Long], records: Array[Array[String]], M: Array[Int], start: Int, n: Int, z: Int): Unit = {
    val actualZ = z % n
    var m = 0
    for (i <- 0 until n / 2) m += M(start + i)

    if (n == 2) {
      // Base case for n=2
      val b = ((1 - M(start)) * M(start + 1)) ^ actualZ
      oSwap(D, records, M, start, start + 1, b)
    } else if (n > 2) {
      val half = n / 2
      orOffCompact(D, records, M, start, half, actualZ % half)
      orOffCompact(D, records, M, start + half, half, (actualZ + m) % half)

      // Branchless conditionals
      // (actualZ + m) >= half  =>  half - 1 - (actualZ + m) < 0 => sign bit is 1
      val cond1 = ((half - 1 - ((actualZ % half) + m)) >>> 31).toInt
      val cond2 = ((half - 1 - actualZ) >>> 31).toInt
      val s = cond1 ^ cond2
      
      for (i <- 0 until half) {
        val b = s ^ (if (i >= ((actualZ + m) % half)) 1 else 0)
        oSwap(D, records, M, start + i, start + i + half, b)
      }
    }
  }

  private def orOffCompact(D: Array[Long], records: Array[Array[Byte]], M: Array[Int], start: Int, n: Int, z: Int): Unit = {
    val actualZ = z % n
    var m = 0
    for (i <- 0 until n / 2) m += M(start + i)

    if (n == 2) {
      // Base case for n=2
      val b = ((1 - M(start)) * M(start + 1)) ^ actualZ
      oSwap(D, records, M, start, start + 1, b)
    } else if (n > 2) {
      val half = n / 2
      orOffCompact(D, records, M, start, half, actualZ % half)
      orOffCompact(D, records, M, start + half, half, (actualZ + m) % half)

      // Branchless conditionals
      // (actualZ + m) >= half  =>  half - 1 - (actualZ + m) < 0 => sign bit is 1
      val cond1 = ((half - 1 - ((actualZ % half) + m)) >>> 31).toInt
      val cond2 = ((half - 1 - actualZ) >>> 31).toInt
      val s = cond1 ^ cond2
      
      for (i <- 0 until half) {
        val b = s ^ (if (i >= ((actualZ + m) % half)) 1 else 0)
        oSwap(D, records, M, start + i, start + i + half, b)
      }
    }
  }

  // ORCOMPACT(D, M): Compact items in D as marked in M. 
  // D and M need not have a power-of-two length.
  def run(D: Array[Long], records: Array[Array[String]], M: Array[Int], start: Int, n: Int): Unit = {
    if (n <= 1) return
    
    // n1 = 2^floor(log2(n))
    var n1 = 1
    while (n1 * 2 <= n) n1 *= 2
    val n2 = n - n1

    if (n2 == 0) {
      orOffCompact(D, records, M, start, n, 0)
      return
    }

    var m = 0
    for (i <- 0 until n2) m += M(start + i)

    run(D, records, M, start, n2)
    orOffCompact(D, records, M, start + n2, n1, n1 - n2 + m)

    for (i <- 0 until n2) {
      // Branchless check if i >= m  =>  1 - sign bit of (i - m)
      val b = 1 - ((i - m) >>> 31).toInt
      oSwap(D, records, M, start + i, start + i + n1, b)
    }
  }

  def run(D: Array[Long], records: Array[Array[Byte]], M: Array[Int], start: Int, n: Int): Unit = {
    if (n <= 1) return
    
    // n1 = 2^floor(log2(n))
    var n1 = 1
    while (n1 * 2 <= n) n1 *= 2
    val n2 = n - n1

    if (n2 == 0) {
      orOffCompact(D, records, M, start, n, 0)
      return
    }

    var m = 0
    for (i <- 0 until n2) m += M(start + i)

    run(D, records, M, start, n2)
    orOffCompact(D, records, M, start + n2, n1, n1 - n2 + m)

    for (i <- 0 until n2) {
      // Branchless check if i >= m  =>  1 - sign bit of (i - m)
      val b = 1 - ((i - m) >>> 31).toInt
      oSwap(D, records, M, start + i, start + i + n1, b)
    }
  }
}
