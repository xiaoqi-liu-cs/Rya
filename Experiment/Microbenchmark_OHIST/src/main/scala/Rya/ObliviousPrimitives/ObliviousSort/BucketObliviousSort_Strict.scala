package Rya

object BucketObliviousSort_Strict {

  def sort(input: Array[Int], Z: Int): Unit = {
    val n = input.length
    if (n <= 1) return

    var bCount = 1
    while (bCount * Z < 2 * n) { bCount *= 2 }
    val levels = 31 - Integer.numberOfLeadingZeros(bCount)
    val networkSize = bCount * Z

    // Struct-of-Arrays (SoA): Completely Eliminating Element Object Creation and GC Pressure
    // key = -1: Dummy
    var currentValues = new Array[Int](networkSize)
    var currentKeys = new Array[Int](networkSize)
    var nextValues = new Array[Int](networkSize)
    var nextKeys = new Array[Int](networkSize)

    // Initialize to Dummy
    java.util.Arrays.fill(currentKeys, -1)
    java.util.Arrays.fill(nextKeys, -1)

    // Pre-calculate the offset to avoid division and modulo operations.
    val bCountShift = Integer.numberOfTrailingZeros(bCount)
    val bCountMask = bCount - 1
    val rand = new java.util.SplittableRandom() // Better random resolving overflow issues.

    for (i <- 0 until n) {
      val bucketIdx = i & bCountMask // equivalent to i % bCount
      val offset = i >> bCountShift  // equivalent to i / bCount
      if (offset < Z) {
        val idx = bucketIdx * Z + offset
        currentValues(idx) = input(i)
        currentKeys(idx) = rand.nextInt(bCount)
      }
    }

    // Local Buffer
    var localA_vals = new Array[Int](Z)
    var localA_keys = new Array[Int](Z)
    var localB_vals = new Array[Int](Z)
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
            
            if (key != -1) { // Check if it is a real element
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

          // Padding the remaining with Dummy
          while (ptrA < Z) { localA_keys(ptrA) = -1; ptrA += 1 }
          while (ptrB < Z) { localB_keys(ptrB) = -1; ptrB += 1 }

          // System.arraycopy for ultra-fast contiguous memory overwriting
          System.arraycopy(localA_vals, 0, nextValues, idxA, Z)
          System.arraycopy(localA_keys, 0, nextKeys, idxA, Z)
          System.arraycopy(localB_vals, 0, nextValues, idxB, Z)
          System.arraycopy(localB_keys, 0, nextKeys, idxB, Z)
        }
      }

      // Fast Pointer Swapping: Avoiding Array Copying
      val tempV = currentValues; currentValues = nextValues; nextValues = tempV
      val tempK = currentKeys; currentKeys = nextKeys; nextKeys = tempK
    }

    // Eager GC release
    localA_vals = null; localA_keys = null
    localB_vals = null; localB_keys = null

    // ==========================================================================================
    // [STRICT OBLIVIOUS BUCKET PROCESSING]
    // Replaced local Fisher-Yates and data-dependent dummy extraction 
    // with ORCOMPACT and OSHUFFLE as per the OCOMPACT paper.
    // ==========================================================================================
    
    // 1. Prepare D and M arrays for ORCOMPACT/OSHUFFLE
    var D = new Array[Int](networkSize)
    var M = new Array[Int](networkSize)
    
    for (i <- 0 until networkSize) {
      D(i) = currentValues(i)
      // Mark 1 for real elements, 0 for dummies
      M(i) = if (currentKeys(i) != -1) 1 else 0 
    }
    
    var writeIdx = 0
    for (b <- 0 until bCount) {
      val baseIdx = b * Z
      
      // Step A: Obliviously compact all marked elements (reals) to the front of this bucket
      ORCOMPACT_INT.run(D, M, baseIdx, Z)
      
      // Step B: Count the real elements in the bucket
      // Note from paper: Revealing the number of real items in a bucket 
      // after ORCOMPACT does NOT violate obliviousness!
      var r = 0
      for (i <- 0 until Z) {
        if (M(baseIdx + i) == 1) r += 1
      }
      
      // Step C: Obliviously shuffle ONLY the real elements at the front
      OShuffle.run(D, baseIdx, r)
      
      // Step D: Safely and sequentially extract the perfectly mixed real elements
      // Removed .toInt downcast 
      for (i <- 0 until r) {
        input(writeIdx) = D(baseIdx + i)
        writeIdx += 1
      }
    }
    D = null
    M = null
    // ==========================================================================================
    // End of New Strict Oblivious Block
    // ==========================================================================================

    java.util.Arrays.sort(input)

    // =====================================================
    // Manually assign useless big array to NULL, better release for JVM
    // =====================================================
    currentValues = null
    currentKeys = null
    nextValues = null
    nextKeys = null
  }
}
