package Rya

// <<<< MODIFIED: Strict Bucket Oblivious Sort adapted for packed Long (Key + Count) >>>>
object BucketObliviousSort_Strict_KeyCounterPair {

  // Embedded Oblivious Compact and Shuffle for Longs to maintain Strictness
  private object OCOMPACT_KeyCounterPair {
    def oSwap(D: Array[Long], M: Array[Int], i: Int, j: Int, b: Int): Unit = {
      val di = D(i)
      val dj = D(j)
      if (b == 1) { D(i) = dj; D(j) = di } else { D(i) = di; D(j) = dj }
      if (M != null) {
        val mask = if (b == 1) -1 else 0
        val temp = M(i) ^ M(j)
        M(i) ^= temp & mask
        M(j) ^= temp & mask
      }
    }
    def run(D: Array[Long], M: Array[Int], start: Int, n: Int): Unit = {
      if (n <= 1) return
      var n1 = 1
      while (n1 * 2 <= n) n1 *= 2
      val n2 = n - n1
      if (n2 == 0) { orOffCompact(D, M, start, n, 0); return }
      var m = 0
      for (i <- 0 until n2) m += M(start + i)
      run(D, M, start, n2)
      orOffCompact(D, M, start + n2, n1, n1 - n2 + m)
      for (i <- 0 until n2) {
        val b = if (i >= m) 1 else 0
        oSwap(D, M, start + i, start + i + n1, b)
      }
    }
    private def orOffCompact(D: Array[Long], M: Array[Int], start: Int, n: Int, z: Int): Unit = {
      val actualZ = z % n
      var m = 0
      for (i <- 0 until n / 2) m += M(start + i)
      if (n == 2) {
        val b = ((1 - M(start)) * M(start + 1)) ^ actualZ
        oSwap(D, M, start, start + 1, b)
      } else if (n > 2) {
        val half = n / 2
        orOffCompact(D, M, start, half, actualZ % half)
        orOffCompact(D, M, start + half, half, (actualZ + m) % half)
        val s = (if (((actualZ % half) + m) >= half) 1 else 0) ^ (if (actualZ >= half) 1 else 0)
        for (i <- 0 until half) {
          val b = s ^ (if (i >= ((actualZ + m) % half)) 1 else 0)
          oSwap(D, M, start + i, start + i + half, b)
        }
      }
    }
  }

  private object OSHUFFLE_KeyCounterPair {
    def run(D: Array[Long], start: Int, n: Int): Unit = {
      val M = new Array[Int](D.length)
      runRecursive(D, M, start, n)
    }
    private def runRecursive(D: Array[Long], M: Array[Int], start: Int, n: Int): Unit = {
      if (n <= 1) return
      if (n == 2) {
        val b = scala.util.Random.nextInt(2)
        OCOMPACT_KeyCounterPair.oSwap(D, null, start, start + 1, b)
      } else if (n > 2) {
        var leftToMark = n / 2
        var totalLeft = n
        for (i <- 0 until n) {
          val randomCoin = scala.util.Random.nextInt(totalLeft)
          val markElement = if (randomCoin >= (totalLeft - leftToMark)) 1 else 0
          M(start + i) = markElement
          leftToMark -= markElement
          totalLeft -= 1
        }
        OCOMPACT_KeyCounterPair.run(D, M, start, n)
        val mid = n / 2
        runRecursive(D, M, start, mid)
        runRecursive(D, M, start + mid, n - mid)
      }
    }
  }

  def sort(input: Array[Long], Z: Int): Unit = {
    val n = input.length
    if (n <= 1) return

    var bCount = 1
    while (bCount * Z < 2 * n) { bCount *= 2 }
    val levels = 31 - Integer.numberOfLeadingZeros(bCount)
    val networkSize = bCount * Z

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

    var D = new Array[Long](networkSize)
    var M = new Array[Int](networkSize)
    
    for (i <- 0 until networkSize) {
      D(i) = currentValues(i)
      M(i) = if (currentKeys(i) != -1) 1 else 0 
    }
    
    var writeIdx = 0
    for (b <- 0 until bCount) {
      val baseIdx = b * Z
      
      OCOMPACT_KeyCounterPair.run(D, M, baseIdx, Z)
      
      var r = 0
      for (i <- 0 until Z) {
        if (M(baseIdx + i) == 1) r += 1
      }
      
      OSHUFFLE_KeyCounterPair.run(D, baseIdx, r)
      
      for (i <- 0 until r) {
        input(writeIdx) = D(baseIdx + i)
        writeIdx += 1
      }
    }
    D = null
    M = null

    java.util.Arrays.sort(input)

    currentValues = null; currentKeys = null
    nextValues = null; nextKeys = null
  }
}
