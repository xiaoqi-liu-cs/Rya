package SortAlignVsSODASparkClusters

/**
 * Goodrich Reverse TightCompact (Reverse Butterfly Network)
 * It calculates the relative expansion factor (RS_distance = destination - current_index)
 * and resolves the bits layer by layer from log2(N)-1 down to 0.
 */
object ReverseTightCompact {

  // Branchless Oblivious Swap
  def oSwap(D: Array[Long], i: Int, j: Int, b: Int): Unit = {
    val mask = -(b.toLong) 
    val temp = D(i) ^ D(j)
    D(i) ^= (temp & mask)
    D(j) ^= (temp & mask)
  }

  def run(D: Array[Long], N: Int): Unit = {
    if (N <= 1) return

    // =============================================================================
    // 2^N PADDING
    // If N is not a power of 2, pad it to the next power of 2 internally
    var nextPow2 = 1
    while (nextPow2 < N) nextPow2 *= 2
    if (nextPow2 > N) {
      val paddedD = new Array[Long](nextPow2)
      System.arraycopy(D, 0, paddedD, 0, N)
      
      // Fill the remaining space with dummy elements targeting their original indices
      for (i <- N until nextPow2) {
        paddedD(i) = (-1L << 32) | (i.toLong & 0xFFFFFFFFL)
      }
      
      // Recursively run the reverse algorithm on the padded array
      run(paddedD, nextPow2)
      
      // Copy the first N elements back to the original array 
      // (Items will naturally fall back to their correct original N indices)
      System.arraycopy(paddedD, 0, D, 0, N)
      return
    }
    // =============================================================================

    var rsDistance = new Array[Int](N)
    var r = 0

    // Calculate the relative expansion factor for each valid item.
    for (i <- 0 until N) {
      val pair = D(i)
      val key = (pair >>> 32).toInt
      val loc = pair.toInt
      
      // Branchless check if key != -1
      // If key == -1, key + 1 == 0. If key != -1, key + 1 != 0.
      val diff = key + 1
      val isReal = ((diff | -diff) >>> 31).toInt
      
      // rsDistance[i] = destinations[i] - i
      // 'loc' stores the original destination
      val shiftDistance = loc - i
      rsDistance(i) = isReal * shiftDistance
      r += isReal
    }

    // Calculate EN_l = log2(N) - 1
    var enL = 0
    var temp = N
    while (temp > 1) {
      temp /= 2
      enL += 1
    }
    enL -= 1 

    // Process the Expansion Network (Reverse Butterfly)
    for (level <- enL to 0 by -1) {
      val comparatorDist = 1 << level
      val numOswaps = N - comparatorDist
      
      var sopIndex = N - 1
      var fopIndex = sopIndex - comparatorDist

      for (i <- 0 until numOswaps) {
        // Extract the bit for the current level
        val moveDist = rsDistance(fopIndex) & (1 << level)
        
        // Branchless check if moveDist > 0
        val distFlag = ((moveDist | -moveDist) >>> 31).toInt

        // Perform the oblivious swap
        oSwap(D, fopIndex, sopIndex, distFlag)

        // Adjust RS_distance[fop_index] -= move_dist
        val appliedMoveDist = moveDist * distFlag
        rsDistance(fopIndex) -= appliedMoveDist

        // Obliviously swap the distances using distFlag
        val currentFop = rsDistance(fopIndex)
        val currentSop = rsDistance(sopIndex)

        rsDistance(sopIndex) = (distFlag * currentFop) + ((1 - distFlag) * currentSop)
        rsDistance(fopIndex) = (1 - distFlag) * currentFop

        sopIndex -= 1
        fopIndex -= 1
      }
    }
    
    // Release large distance array memory to relieve GC
    rsDistance = null
  }
}
