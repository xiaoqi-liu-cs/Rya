package Rya

object OBIN {

  /**
   * Oblivious Bin Packing, following the algorithm from https://eprint.iacr.org/2016/1084.pdf page 47
   * @param inputKeys: the keys extracted from the OHIST network
   * @param inputCounts: the counts extracted from the OHIST network
   * @param globalKeys: the canonical order of data
   * @return: Local histogram with CANONICAL order
   */
  def runOBIN(inputKeys: Array[Int], inputCounts: Array[Int], globalKeys: Array[Int]): Array[Int] = {

    val Z = 1 // we can perform the bin-packing with O(1) sized bins, here Z=1
    val B = globalKeys.length
    val N = inputKeys.length

    // ==========================================
    // Step 0: Inputs
    // ==========================================
    // [OPTIMIZATION: 5 parallel primitive arrays instead of Array[ObinPacket]]
    val totalSize = N + B * Z
    var keys = new Array[Int](totalSize)
    var counts = new Array[Int](totalSize)
    var gs = new Array[Int](totalSize)
    var priorities = new Array[Int](totalSize)
    var tags = new Array[Int](totalSize)
    var wIdx = 0
    
    for (i <- 0 until N) {
      val k = inputKeys(i)
      val c = inputCounts(i)
      if (k == -1) { 
        // -1 represents dummy
        keys(wIdx) = -1; counts(wIdx) = 0; gs(wIdx) = Int.MaxValue; priorities(wIdx) = -2; tags(wIdx) = 2
      } else {
        // Real element
        keys(wIdx) = k; counts(wIdx) = c; gs(wIdx) = k; priorities(wIdx) = 1; tags(wIdx) = 0
      }
      wIdx += 1
    }
    
    // ==========================================
    // Step 1: Append Z filler elements for each group
    // ==========================================
    for (g <- 0 until B) {
      for (_ <- 0 until Z) {
        keys(wIdx) = -1; counts(wIdx) = 0; gs(wIdx) = g; priorities(wIdx) = -1; tags(wIdx) = 0
        wIdx += 1
      }
    }

    // ==========================================
    // Step 2: Obliviously sort by group number, placing all dummies at the end.
    // Higher priority in front, fillers after real elements.
    // ==========================================
    // [OPTIMIZATION: Replaced slow lambda Function2 with a simple flag `cmpType = 1`]
    OSORT_OBIN.runOSORT_OBIN(keys, counts, gs, priorities, tags, 1)
    
    // ==========================================
    // Step 3: Oblivious propagation algorithm. Find leftmost in group.
    // ==========================================
    if (totalSize > 0) {
      var currentOffset = 1
      for (i <- 0 until totalSize) {
        if (gs(i) == Int.MaxValue) { // isDummy check
          tags(i) = 2 
        } else {
          if (i > 0 && gs(i) == gs(i - 1) && gs(i) != Int.MaxValue) {
            currentOffset += 1
          } else {
            currentOffset = 1 
          }
          if (currentOffset > Z) tags(i) = 1 else tags(i) = 0
        }
      }
    }

    // ==========================================
    // Step 4: Oblivious sort placing 'excess' and all 'dummies' at the end.
    // 'excess' should appear before 'dummies'.
    // ==========================================
    // [OPTIMIZATION: Replaced slow lambda Function2 with a simple flag `cmpType = 2`]
    OSORT_OBIN.runOSORT_OBIN(keys, counts, gs, priorities, tags, 2)

    // ==========================================
    // Step 5 & 6: Extract final counts
    // ==========================================
    val finalCounts = new Array[Int](B * Z)
    System.arraycopy(counts, 0, finalCounts, 0, B * Z)

    // =====================================================
    // Explicit GC release of giant arrays
    // =====================================================
    keys = null; counts = null; gs = null; priorities = null; tags = null

    finalCounts
  }
}
