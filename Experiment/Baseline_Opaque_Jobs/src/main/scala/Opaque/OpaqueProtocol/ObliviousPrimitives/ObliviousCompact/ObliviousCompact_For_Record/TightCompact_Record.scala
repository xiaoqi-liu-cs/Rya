package Opaque

/**
 * Goodrich's Tight Compaction (Butterfly Network Version)
 * It uses a deterministic routing network based on Left-Shift (LS) distances.
 */
object TightCompact_Record {

  // Branchless Oblivious Swap to prevent instruction-trace side channels
  def oSwap(D: Array[Long], records: Array[Array[String]], i: Int, j: Int, b: Int): Unit = {
    val mask = -(b.toLong) 
    val temp = D(i) ^ D(j)
    D(i) ^= (temp & mask)
    D(j) ^= (temp & mask)
    
    val rI = records(i)
    val rJ = records(j)
    records(i) = if (b == 1) rJ else rI
    records(j) = if (b == 1) rI else rJ
  }

  def oSwap(D: Array[Long], records: Array[Array[Byte]], i: Int, j: Int, b: Int): Unit = {
    val mask = -(b.toLong) 
    val temp = D(i) ^ D(j)
    D(i) ^= (temp & mask)
    D(j) ^= (temp & mask)
    
    val rI = records(i)
    val rJ = records(j)
    records(i) = if (b == 1) rJ else rI
    records(j) = if (b == 1) rI else rJ
  }

  // Runs the Butterfly Network Tight Compaction
  def run(buf: Array[Long], records: Array[Array[String]], N: Int, selectedList: Array[Int]): Unit = {
    if (N <= 1) return

    // =============================================================================
    // 2^N PADDING
    // If N is not a power of 2, pad it to the next power of 2 internally
    var nextPow2 = 1
    while (nextPow2 < N) nextPow2 *= 2
    if (nextPow2 > N) {
      val paddedBuf = new Array[Long](nextPow2)
      val paddedRecords = new Array[Array[String]](nextPow2)
      val paddedSelected = new Array[Int](nextPow2)
      System.arraycopy(buf, 0, paddedBuf, 0, N)
      System.arraycopy(records, 0, paddedRecords, 0, N)
      System.arraycopy(selectedList, 0, paddedSelected, 0, N)
      
      val dummyRecord = Array.empty[String]
      // Fill the remaining space with dummy elements
      for (i <- N until nextPow2) {
        // High 32-bits: key = -1, Low 32-bits: location = i
        paddedBuf(i) = (-1L << 32) | (i.toLong & 0xFFFFFFFFL) 
        paddedRecords(i) = dummyRecord
        paddedSelected(i) = 0
      }
      
      // Recursively run the algorithm on the padded power-of-2 array
      run(paddedBuf, paddedRecords, nextPow2, paddedSelected)
      
      // Copy the first N elements back to the original array (valid items are compacted to the front)
      System.arraycopy(paddedBuf, 0, buf, 0, N)
      System.arraycopy(paddedRecords, 0, records, 0, N)
      return
    }
    // =============================================================================

    var lsDistance = new Array[Int](N)
    var rpEnd = 0

    // Step 1: Compute Left-Shift (LS) distances obliviously
    for (k <- 0 until N) {
      val realFlag = selectedList(k)
      val shiftDistance = k - rpEnd
      
      // Oblivious Set: LS_distance[k] = shiftDistance if realFlag == 1 else 0
      lsDistance(k) = shiftDistance * realFlag
      rpEnd += realFlag
    }

    // Calculate log2(N) for the number of layers in the network
    var tcnL = 0
    var temp = N
    while (temp > 1) {
      temp /= 2
      tcnL += 1
    }

    // Step 2: Process the Tight Compaction Network (TCN)
    for (level <- 0 until tcnL) {
      val comparatorDist = 1 << level
      val numOswaps = N - comparatorDist
      
      var fopIndex = 0
      var sopIndex = comparatorDist

      for (i <- 0 until numOswaps) {
        // Extract the target bit from the shift distance
        val moveDist = lsDistance(sopIndex) & ((1 << (level + 1)) - 1)
        
        // Branchless check if moveDist > 0. 
        // If moveDist > 0, moveDist | -moveDist sets the sign bit (bit 31) to 1.
        val distFlag = ((moveDist | -moveDist) >>> 31).toInt

        // Oblivious swap of the data elements
        oSwap(buf, records, fopIndex, sopIndex, distFlag)

        // Adjust LS_distance array obliviously after the swap
        val appliedMoveDist = moveDist * distFlag
        lsDistance(sopIndex) -= appliedMoveDist

        val currentSop = lsDistance(sopIndex)
        val currentFop = lsDistance(fopIndex)

        // Oblivious Set value updates
        lsDistance(fopIndex) = (distFlag * currentSop) + ((1 - distFlag) * currentFop)
        lsDistance(sopIndex) = (1 - distFlag) * currentSop

        fopIndex += 1
        sopIndex += 1
      }
    }
    
    // Manually set the huge distance array to null to relieve JVM GC pressure
    lsDistance = null
  }

  def run(buf: Array[Long], records: Array[Array[Byte]], N: Int, selectedList: Array[Int]): Unit = {
    if (N <= 1) return

    // =============================================================================
    // 2^N PADDING
    // If N is not a power of 2, pad it to the next power of 2 internally
    var nextPow2 = 1
    while (nextPow2 < N) nextPow2 *= 2
    if (nextPow2 > N) {
      val paddedBuf = new Array[Long](nextPow2)
      val paddedRecords = new Array[Array[Byte]](nextPow2)
      val paddedSelected = new Array[Int](nextPow2)
      System.arraycopy(buf, 0, paddedBuf, 0, N)
      System.arraycopy(records, 0, paddedRecords, 0, N)
      System.arraycopy(selectedList, 0, paddedSelected, 0, N)
      
      val dummyRecord = Array.emptyByteArray
      // Fill the remaining space with dummy elements
      for (i <- N until nextPow2) {
        // High 32-bits: key = -1, Low 32-bits: location = i
        paddedBuf(i) = (-1L << 32) | (i.toLong & 0xFFFFFFFFL) 
        paddedRecords(i) = dummyRecord
        paddedSelected(i) = 0
      }
      
      // Recursively run the algorithm on the padded power-of-2 array
      run(paddedBuf, paddedRecords, nextPow2, paddedSelected)
      
      // Copy the first N elements back to the original array (valid items are compacted to the front)
      System.arraycopy(paddedBuf, 0, buf, 0, N)
      System.arraycopy(paddedRecords, 0, records, 0, N)
      return
    }
    // =============================================================================

    var lsDistance = new Array[Int](N)
    var rpEnd = 0

    // Step 1: Compute Left-Shift (LS) distances obliviously
    for (k <- 0 until N) {
      val realFlag = selectedList(k)
      val shiftDistance = k - rpEnd
      
      // Oblivious Set: LS_distance[k] = shiftDistance if realFlag == 1 else 0
      lsDistance(k) = shiftDistance * realFlag
      rpEnd += realFlag
    }

    // Calculate log2(N) for the number of layers in the network
    var tcnL = 0
    var temp = N
    while (temp > 1) {
      temp /= 2
      tcnL += 1
    }

    // Step 2: Process the Tight Compaction Network (TCN)
    for (level <- 0 until tcnL) {
      val comparatorDist = 1 << level
      val numOswaps = N - comparatorDist
      
      var fopIndex = 0
      var sopIndex = comparatorDist

      for (i <- 0 until numOswaps) {
        // Extract the target bit from the shift distance
        val moveDist = lsDistance(sopIndex) & ((1 << (level + 1)) - 1)
        
        // Branchless check if moveDist > 0. 
        // If moveDist > 0, moveDist | -moveDist sets the sign bit (bit 31) to 1.
        val distFlag = ((moveDist | -moveDist) >>> 31).toInt

        // Oblivious swap of the data elements
        oSwap(buf, records, fopIndex, sopIndex, distFlag)

        // Adjust LS_distance array obliviously after the swap
        val appliedMoveDist = moveDist * distFlag
        lsDistance(sopIndex) -= appliedMoveDist

        val currentSop = lsDistance(sopIndex)
        val currentFop = lsDistance(fopIndex)

        // Oblivious Set value updates
        lsDistance(fopIndex) = (distFlag * currentSop) + ((1 - distFlag) * currentFop)
        lsDistance(sopIndex) = (1 - distFlag) * currentSop

        fopIndex += 1
        sopIndex += 1
      }
    }
    
    // Manually set the huge distance array to null to relieve JVM GC pressure
    lsDistance = null
  }
}
