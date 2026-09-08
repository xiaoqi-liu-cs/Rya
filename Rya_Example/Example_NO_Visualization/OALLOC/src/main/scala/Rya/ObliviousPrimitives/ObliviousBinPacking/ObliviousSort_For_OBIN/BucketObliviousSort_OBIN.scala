package Rya

object BucketObliviousSort_OBIN {

  // [OPTIMIZATION: 3-Way Partition (Dutch National Flag) QuickSort]
  // This completely fixes the StackOverflowError. 
  // It efficiently handles arrays with millions of duplicate elements (e.g., massive amounts of Dummy items).
  private def finalQuickSort(keys: Array[Int], counts: Array[Int], gs: Array[Int], priorities: Array[Int], tags: Array[Int], low: Int, high: Int, cmpType: Int): Unit = {
    if (low >= high) return

    // Pick middle element as pivot to avoid worst-case on mostly sorted arrays
    val pivotIdx = low + (high - low) / 2
    swapAll(keys, counts, gs, priorities, tags, low, pivotIdx)

    var lt = low
    var gt = high
    var i = low + 1

    while (i <= gt) {
      val cmp = OSORT_OBIN.compare(gs, priorities, tags, i, lt, cmpType)
      if (cmp < 0) {
        swapAll(keys, counts, gs, priorities, tags, lt, i)
        lt += 1
        i += 1
      } else if (cmp > 0) {
        swapAll(keys, counts, gs, priorities, tags, i, gt)
        gt -= 1
      } else {
        i += 1
      }
    }

    // Elements between lt and gt are identical to the pivot, skip them!
    finalQuickSort(keys, counts, gs, priorities, tags, low, lt - 1, cmpType)
    finalQuickSort(keys, counts, gs, priorities, tags, gt + 1, high, cmpType)
  }
  
  @inline private def swapAll(keys: Array[Int], counts: Array[Int], gs: Array[Int], priorities: Array[Int], tags: Array[Int], i: Int, j: Int): Unit = {
    var tmp = keys(i); keys(i) = keys(j); keys(j) = tmp
    tmp = counts(i); counts(i) = counts(j); counts(j) = tmp
    tmp = gs(i); gs(i) = gs(j); gs(j) = tmp
    tmp = priorities(i); priorities(i) = priorities(j); priorities(j) = tmp
    tmp = tags(i); tags(i) = tags(j); tags(j) = tmp
  }

  def sort(keys: Array[Int], counts: Array[Int], gs: Array[Int], priorities: Array[Int], tags: Array[Int], Z: Int, cmpType: Int): Unit = {
    val n = keys.length
    if (n <= 1) return

    var bCount = 1
    while (bCount * Z < 2 * n) { bCount *= 2 }
    
    val levels = 31 - Integer.numberOfLeadingZeros(bCount)
    val networkSize = bCount * Z

    // Network Buffers
    var currRouteKeys = new Array[Int](networkSize)
    var nextRouteKeys = new Array[Int](networkSize)
    var currKeys = new Array[Int](networkSize); var nextKeys = new Array[Int](networkSize)
    var currCounts = new Array[Int](networkSize); var nextCounts = new Array[Int](networkSize)
    var currGs = new Array[Int](networkSize); var nextGs = new Array[Int](networkSize)
    var currPrios = new Array[Int](networkSize); var nextPrios = new Array[Int](networkSize)
    var currTags = new Array[Int](networkSize); var nextTags = new Array[Int](networkSize)

    // Initialize to Dummy
    java.util.Arrays.fill(currRouteKeys, -1)
    java.util.Arrays.fill(nextRouteKeys, -1)
    for(i <- 0 until networkSize) {
      currKeys(i) = -1; nextKeys(i) = -1
      currGs(i) = Int.MaxValue; nextGs(i) = Int.MaxValue
      currTags(i) = 2; nextTags(i) = 2
    }

    val bCountShift = Integer.numberOfTrailingZeros(bCount)
    val bCountMask = bCount - 1
    val rand = new java.util.SplittableRandom() 

    for (i <- 0 until n) {
      val bucketIdx = i & bCountMask 
      val offset = i >> bCountShift  
      if (offset < Z) {
        val idx = bucketIdx * Z + offset
        currKeys(idx) = keys(i); currCounts(idx) = counts(i); currGs(idx) = gs(i); currPrios(idx) = priorities(i); currTags(idx) = tags(i)
        currRouteKeys(idx) = rand.nextInt(bCount)
      }
    }

    var localA_rk = new Array[Int](Z); var localB_rk = new Array[Int](Z)
    var localA_k = new Array[Int](Z); var localB_k = new Array[Int](Z)
    var localA_c = new Array[Int](Z); var localB_c = new Array[Int](Z)
    var localA_g = new Array[Int](Z); var localB_g = new Array[Int](Z)
    var localA_p = new Array[Int](Z); var localB_p = new Array[Int](Z)
    var localA_t = new Array[Int](Z); var localB_t = new Array[Int](Z)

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
            val rkey = currRouteKeys(srcIdx)
            
            if (rkey != -1) { 
              if ((rkey & currentBitMask) == 0) {
                localA_k(ptrA) = currKeys(srcIdx); localA_c(ptrA) = currCounts(srcIdx); localA_g(ptrA) = currGs(srcIdx); localA_p(ptrA) = currPrios(srcIdx); localA_t(ptrA) = currTags(srcIdx)
                localA_rk(ptrA) = rkey
                ptrA += 1
              } else {
                localB_k(ptrB) = currKeys(srcIdx); localB_c(ptrB) = currCounts(srcIdx); localB_g(ptrB) = currGs(srcIdx); localB_p(ptrB) = currPrios(srcIdx); localB_t(ptrB) = currTags(srcIdx)
                localB_rk(ptrB) = rkey
                ptrB += 1
              }
            }
          }

          while (ptrA < Z) { localA_rk(ptrA) = -1; localA_k(ptrA) = -1; localA_g(ptrA) = Int.MaxValue; localA_t(ptrA) = 2; ptrA += 1 }
          while (ptrB < Z) { localB_rk(ptrB) = -1; localB_k(ptrB) = -1; localB_g(ptrB) = Int.MaxValue; localB_t(ptrB) = 2; ptrB += 1 }

          System.arraycopy(localA_rk, 0, nextRouteKeys, idxA, Z); System.arraycopy(localB_rk, 0, nextRouteKeys, idxB, Z)
          System.arraycopy(localA_k, 0, nextKeys, idxA, Z); System.arraycopy(localB_k, 0, nextKeys, idxB, Z)
          System.arraycopy(localA_c, 0, nextCounts, idxA, Z); System.arraycopy(localB_c, 0, nextCounts, idxB, Z)
          System.arraycopy(localA_g, 0, nextGs, idxA, Z); System.arraycopy(localB_g, 0, nextGs, idxB, Z)
          System.arraycopy(localA_p, 0, nextPrios, idxA, Z); System.arraycopy(localB_p, 0, nextPrios, idxB, Z)
          System.arraycopy(localA_t, 0, nextTags, idxA, Z); System.arraycopy(localB_t, 0, nextTags, idxB, Z)
        }
      }

      val trk = currRouteKeys; currRouteKeys = nextRouteKeys; nextRouteKeys = trk
      val tk = currKeys; currKeys = nextKeys; nextKeys = tk
      val tc = currCounts; currCounts = nextCounts; nextCounts = tc
      val tg = currGs; currGs = nextGs; nextGs = tg
      val tp = currPrios; currPrios = nextPrios; nextPrios = tp
      val tt = currTags; currTags = nextTags; nextTags = tt
    }

    // Eager GC release for large local buffers
    localA_rk = null; localB_rk = null; localA_k = null; localB_k = null; localA_c = null; localB_c = null;
    localA_g = null; localB_g = null; localA_p = null; localB_p = null; localA_t = null; localB_t = null

    for (b <- 0 until bCount) {
      val baseIdx = b * Z
      for (i <- Z - 1 to 1 by -1) {
        val j = rand.nextInt(i + 1)
        swapAll(currKeys, currCounts, currGs, currPrios, currTags, baseIdx + i, baseIdx + j)
        val tr = currRouteKeys(baseIdx + i); currRouteKeys(baseIdx + i) = currRouteKeys(baseIdx + j); currRouteKeys(baseIdx + j) = tr
      }
    }

    var writeIdx = 0
    for (i <- 0 until networkSize) {
      if (currRouteKeys(i) != -1) {
        keys(writeIdx) = currKeys(i); counts(writeIdx) = currCounts(i); gs(writeIdx) = currGs(i); priorities(writeIdx) = currPrios(i); tags(writeIdx) = currTags(i)
        writeIdx += 1
      }
    }
    // Eager GC release for large local buffers
    currRouteKeys = null; nextRouteKeys = null; currKeys = null; nextKeys = null; currCounts = null; nextCounts = null;
    currGs = null; nextGs = null; currPrios = null; nextPrios = null; currTags = null; nextTags = null

    // =====================================================
    // Final Sort: Custom Zero-Allocation Quicksort
    // =====================================================
    finalQuickSort(keys, counts, gs, priorities, tags, 0, n - 1, cmpType)
  }
}
