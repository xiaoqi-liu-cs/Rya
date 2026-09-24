package Rya

// <<<< MODIFIED: Bucket Oblivious Sort adapted for packed Long (Key + Count) >>>>
object BucketObliviousSort_KeyCounterPair {

  def sort(input: Array[Long], Z: Int): Unit = {
    val n = input.length
    if (n <= 1) return

    var bCount = 1
    while (bCount * Z < (n << 1)) { bCount <<= 1 }
    
    val levels = 31 - Integer.numberOfLeadingZeros(bCount)
    val networkSize = bCount * Z

    // currentValues holds the packed Longs, currentKeys holds the routing tags (Int)
    var currentValues = new Array[Long](networkSize)
    var currentKeys = new Array[Int](networkSize)
    var nextValues = new Array[Long](networkSize)
    var nextKeys = new Array[Int](networkSize)

    java.util.Arrays.fill(currentKeys, -1)
    java.util.Arrays.fill(nextKeys, -1)

    val bCountShift = Integer.numberOfTrailingZeros(bCount)
    val bCountMask = bCount - 1
    val rand = new java.util.SplittableRandom()

    for (i <- 0 until n) {
      val bucketIdx = i & bCountMask
      val offset = i >> bCountShift
      if (offset < Z) {
        val idx = bucketIdx * Z + offset
        currentValues(idx) = input(i)
        currentKeys(idx) = rand.nextInt(bCount)
      }
    }

    var localA_vals = new Array[Long](Z)
    var localA_keys = new Array[Int](Z)
    var localB_vals = new Array[Long](Z)
    var localB_keys = new Array[Int](Z)

    for (level <- 0 until levels) {
      val currentBitMask = 1 << (levels - 1 - level)
      val distance = 1 << (levels - 1 - level)

      for (i <- 0 until bCount) {
        if ((i & distance) == 0) {
          val partner = i + distance
          val idxA = i * Z
          val idxB = partner * Z
          var ptrA = 0
          var ptrB = 0

          for (offset <- 0 until (2 * Z)) {
            val srcIdx = if (offset < Z) idxA + offset else idxB + offset - Z
            val key = currentKeys(srcIdx)
            
            if (key != -1) { 
              if ((key & currentBitMask) == 0) {
                if (ptrA >= Z) throw new RuntimeException(s"Bucket Overflow at A! Level:$level")
                localA_vals(ptrA) = currentValues(srcIdx)
                localA_keys(ptrA) = key
                ptrA += 1
              } else {
                if (ptrB >= Z) throw new RuntimeException(s"Bucket Overflow at B! Level:$level")
                localB_vals(ptrB) = currentValues(srcIdx)
                localB_keys(ptrB) = key
                ptrB += 1
              }
            }
          }

          while (ptrA < Z) { localA_keys(ptrA) = -1; ptrA += 1 }
          while (ptrB < Z) { localB_keys(ptrB) = -1; ptrB += 1 }

          System.arraycopy(localA_vals, 0, nextValues, idxA, Z)
          System.arraycopy(localA_keys, 0, nextKeys, idxA, Z)
          System.arraycopy(localB_vals, 0, nextValues, idxB, Z)
          System.arraycopy(localB_keys, 0, nextKeys, idxB, Z)
        }
      }
      val tempV = currentValues; currentValues = nextValues; nextValues = tempV
      val tempK = currentKeys; currentKeys = nextKeys; nextKeys = tempK
    }

    localA_vals = null; localA_keys = null
    localB_vals = null; localB_keys = null

    for (b <- 0 until bCount) {
      val baseIdx = b * Z
      for (i <- Z - 1 to 1 by -1) {
        val j = rand.nextInt(i + 1)
        val tempV = currentValues(baseIdx + i)
        currentValues(baseIdx + i) = currentValues(baseIdx + j)
        currentValues(baseIdx + j) = tempV
        
        val tempK = currentKeys(baseIdx + i)
        currentKeys(baseIdx + i) = currentKeys(baseIdx + j)
        currentKeys(baseIdx + j) = tempK
      }
    }

    var writeIdx = 0
    for (i <- 0 until networkSize) {
      if (currentKeys(i) != -1) {
        input(writeIdx) = currentValues(i)
        writeIdx += 1
      }
    }

    java.util.Arrays.sort(input)

    currentValues = null; currentKeys = null
    nextValues = null; nextKeys = null
  }
}
