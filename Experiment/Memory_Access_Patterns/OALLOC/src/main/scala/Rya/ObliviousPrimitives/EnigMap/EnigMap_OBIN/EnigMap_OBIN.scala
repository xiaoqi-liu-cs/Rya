package Rya

/**
 * EnigMap External Memory Initialization Engine
 * Implements Section 4.2.2: Warmup Initialization Algorithm (Stage 2)
 */
object EnigMap_OBIN {
  /**
   * Places real elements into target bins and returns the filled bins + the remainder.
   * >>> MODIFIED: [FLATTEN OPTIMIZATION] Uses EnigMap_OSORT for unified dispatch
   */
  def runOBINForEnigMap(
      nodesY: Array[ORAMNode], isDummiesY: Array[Boolean], gsY: Array[Int], 
      numBuckets: Int, Z: Int
  ): (Array[ORAMNode], Array[ORAMNode], Array[Boolean]) = {
    
    val n = nodesY.length
    val totalSize = n + numBuckets * Z
    
    // >>> GC OPTIMIZATION: Changed val to var to allow explicit nullification
    var workNodes = new Array[ORAMNode](totalSize)
    var workGs = new Array[Int](totalSize)
    var workIsFillers = new Array[Boolean](totalSize)
    var workIsDummies = new Array[Boolean](totalSize)
    var workPriorities = new Array[Int](totalSize)
    var workTags = new Array[Int](totalSize)

    // 1. Copy Y and Append Fillers
    System.arraycopy(nodesY, 0, workNodes, 0, n)
    System.arraycopy(gsY, 0, workGs, 0, n)
    System.arraycopy(isDummiesY, 0, workIsDummies, 0, n)
    
    for (i <- 0 until n) {
      workIsFillers(i) = false
      workPriorities(i) = 1
    }

    var wIdx = n
    val dummyNode = ORAMNode.createDummy()
    for (i <- 0 until numBuckets) {
      for (j <- 0 until Z) {
        workNodes(wIdx) = dummyNode
        workGs(wIdx) = i
        workIsFillers(wIdx) = true
        workIsDummies(wIdx) = false
        workPriorities(wIdx) = -1
        wIdx += 1
      }
    }

    // 2. Oblivious sort by group (g)
    EnigMap_OSORT.run(workNodes, workGs, workIsFillers, workIsDummies, workPriorities, workTags, 1)

    // 3. Oblivious propagation algorithm (Calculate offsets)
    var currentOffset = 0
    for (i <- 0 until totalSize) {
      if (workIsDummies(i) || workGs(i) == Int.MaxValue) {
        workTags(i) = 2 // Dummy goes to back
      } else {
        if (i > 0 && workGs(i) == workGs(i - 1)) {
          currentOffset += 1
        } else {
          currentOffset = 1
        }
        if (currentOffset > Z) workTags(i) = 1 else workTags(i) = 0
      }
    }

    // 4. Oblivious sort placing 'excess' (tag=1) and 'dummies' (tag=2) at the end
    EnigMap_OSORT.run(workNodes, workGs, workIsFillers, workIsDummies, workPriorities, workTags, 2)
    
    // 5. Split Out array (Buckets) and Remain array
    val outArray = new Array[ORAMNode](numBuckets * Z)
    for (i <- 0 until numBuckets * Z) {
      outArray(i) = if (workIsFillers(i) || workIsDummies(i)) dummyNode else workNodes(i)
    }

    val remainLen = totalSize - (numBuckets * Z)
    val remainNodes = new Array[ORAMNode](remainLen)
    val remainIsDummies = new Array[Boolean](remainLen)
    
    for (i <- 0 until remainLen) {
      val idx = numBuckets * Z + i
      remainNodes(i) = workNodes(idx)
      remainIsDummies(i) = if (workIsFillers(idx)) true else workIsDummies(idx)
    }

    // >>> GC OPTIMIZATION: Explicitly release memory-heavy internal working arrays
    workNodes = null
    workGs = null
    workIsFillers = null
    workIsDummies = null
    workPriorities = null
    workTags = null

    (outArray, remainNodes, remainIsDummies)
  }
}
