package Rya

/**
 * Implementation of ORSHUFFLE from "Fast Fully Oblivious Compaction and Shuffling" 
 * Puts items in D in uniformly random order in O(n log^2 n) time.
 */
object ORSHUFFLE {

  // Mark random half of boolean array IN-PLACE to prevent O(N^2) memory blowout.
  // Instead of allocating a new Array of size D.length at every recursion level, 
  // we reuse a single global array and only overwrite the [start, start+n) range.
  private def markHalfInPlace(M: Array[Int], start: Int, n: Int): Unit = {
    var leftToMark = n / 2
    var totalLeft = n
    
    for (i <- 0 until n) {      
      val randomCoin = scala.util.Random.nextInt(totalLeft)
      
      val markThreshold = totalLeft - leftToMark
      val markElement = if (randomCoin >= markThreshold) 1 else 0
      
      M(start + i) = markElement
      leftToMark -= markElement
      totalLeft -= 1
    }
  }

  def run(D: Array[Long], start: Int, n: Int): Unit = {
    // Allocate the mask array, and use it for later recursions.
    val M = new Array[Int](D.length)
    runRecursive(D, M, start, n)
  }

  // Internal recursive function that reuses M
  private def runRecursive(D: Array[Long], M: Array[Int], start: Int, n: Int): Unit = {
    if (n <= 1) return
    
    if (n == 2) {
      val b = scala.util.Random.nextInt(2)
      // oSwap to guarantee memory access patterns 
      // remain identical, instead of manual branching.
      ORCOMPACT.oSwap(D, null, start, start + 1, b)
    } else if (n > 2) {
      // Overwrite the relevant segment of the global M array with new random marks
      markHalfInPlace(M, start, n)
      
      // Separate array into two random halves by compacting the marked items to the front
      ORCOMPACT.run(D, M, start, n)
      
      val mid = n / 2
      
      // Left half size: mid. Right half size: n - mid.
      runRecursive(D, M, start, mid)
      runRecursive(D, M, start + mid, n - mid)
    }
  }
}
