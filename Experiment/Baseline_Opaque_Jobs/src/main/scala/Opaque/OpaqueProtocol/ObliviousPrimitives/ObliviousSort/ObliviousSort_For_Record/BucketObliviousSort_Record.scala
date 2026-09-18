package Opaque

object BucketObliviousSort_Record {

  def sort(meta: Array[Long], records: Array[Array[String]], Z: Int): Unit = {
    val n = meta.length
    if (n <= 1) return

    var bCount = 1
    while (bCount * Z < (n << 1)) { bCount <<= 1 }
    
    val levels = 31 - Integer.numberOfLeadingZeros(bCount)
    val networkSize = bCount * Z

    // 1. ORP Phase: We use random 'routeTags' to route elements through Butterfly Network.
    //    We MUST carry 'currentOrigKeys' and 'currentPayloads' along with the tag without modifying them.
    var currentMeta = new Array[Long](networkSize)
    var currentRecords = new Array[Array[String]](networkSize)
    var currentRouteTags = new Array[Int](networkSize)
    
    var nextMeta = new Array[Long](networkSize)
    var nextRecords = new Array[Array[String]](networkSize)
    var nextRouteTags = new Array[Int](networkSize)

    java.util.Arrays.fill(currentRouteTags, -1)
    java.util.Arrays.fill(nextRouteTags, -1)
    java.util.Arrays.fill(currentMeta, Long.MaxValue)

    val sharedDummyRecord = Array.empty[String]
    for (i <- 0 until networkSize) {
      currentRecords(i) = sharedDummyRecord
      nextRecords(i) = sharedDummyRecord
    }

    val bCountShift = Integer.numberOfTrailingZeros(bCount)
    val bCountMask = bCount - 1
    val rand = new java.util.SplittableRandom()

    for (i <- 0 until n) {
      val bucketIdx = i & bCountMask 
      val offset = i >> bCountShift  
      if (offset < Z) {
        val idx = bucketIdx * Z + offset
        currentMeta(idx) = meta(i)                   // Preserve packed meta
        currentRecords(idx) = records(i)             // Preserve records
        currentRouteTags(idx) = rand.nextInt(bCount) // Random tags for Butterfly routing
      }
    }

    var localA_meta = new Array[Long](Z)
    var localA_records = new Array[Array[String]](Z)
    var localA_routeTags = new Array[Int](Z)
    
    var localB_meta = new Array[Long](Z)
    var localB_records = new Array[Array[String]](Z)
    var localB_routeTags = new Array[Int](Z)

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
            val rTag = currentRouteTags(srcIdx)
            if (rTag != -1) { 
              if ((rTag & currentBitMask) == 0) {
                if (ptrA >= Z) throw new RuntimeException(s"Bucket Overflow at A! Level:$level")
                localA_meta(ptrA) = currentMeta(srcIdx)
                localA_records(ptrA) = currentRecords(srcIdx)
                localA_routeTags(ptrA) = rTag
                ptrA += 1
              } else {
                if (ptrB >= Z) throw new RuntimeException(s"Bucket Overflow at B! Level:$level")
                localB_meta(ptrB) = currentMeta(srcIdx)
                localB_records(ptrB) = currentRecords(srcIdx)
                localB_routeTags(ptrB) = rTag
                ptrB += 1
              }
            }
          }

          while (ptrA < Z) { localA_routeTags(ptrA) = -1; ptrA += 1 }
          while (ptrB < Z) { localB_routeTags(ptrB) = -1; ptrB += 1 }

          System.arraycopy(localA_meta, 0, nextMeta, idxA, Z)
          System.arraycopy(localA_records, 0, nextRecords, idxA, Z)
          System.arraycopy(localA_routeTags, 0, nextRouteTags, idxA, Z)
          
          System.arraycopy(localB_meta, 0, nextMeta, idxB, Z)
          System.arraycopy(localB_records, 0, nextRecords, idxB, Z)
          System.arraycopy(localB_routeTags, 0, nextRouteTags, idxB, Z)
        }
      }
      val tempM = currentMeta; currentMeta = nextMeta; nextMeta = tempM
      val tempR = currentRecords; currentRecords = nextRecords; nextRecords = tempR
      val tempT = currentRouteTags; currentRouteTags = nextRouteTags; nextRouteTags = tempT
    }

    localA_meta = null; localA_records = null; localA_routeTags = null
    localB_meta = null; localB_records = null; localB_routeTags = null

    // [NOTE] Local sorting simulated locally
    for (b <- 0 until bCount) {
      val baseIdx = b * Z
      val rand = new java.util.SplittableRandom() // Ensured rand is accessible
      for (i <- Z - 1 to 1 by -1) {
        val j = rand.nextInt(i + 1)
        val tempM = currentMeta(baseIdx + i); currentMeta(baseIdx + i) = currentMeta(baseIdx + j); currentMeta(baseIdx + j) = tempM
        val tempR = currentRecords(baseIdx + i); currentRecords(baseIdx + i) = currentRecords(baseIdx + j); currentRecords(baseIdx + j) = tempR
        val tempT = currentRouteTags(baseIdx + i); currentRouteTags(baseIdx + i) = currentRouteTags(baseIdx + j); currentRouteTags(baseIdx + j) = tempT
      }
    }

    // 2. Plaintext Sort Phase: The array's access pattern has been completely randomized by ORP.
    // Now we perform a deterministic QuickSort based on the ORIGINAL keys, which is perfectly oblivious.
    // We copy valid elements directly into the output arrays, and sort them IN-PLACE!
    var writeIdx = 0
    for (i <- 0 until networkSize) {
      if (currentRouteTags(i) != -1) {
        meta(writeIdx) = currentMeta(i)
        records(writeIdx) = currentRecords(i)
        writeIdx += 1
      }
    }
    
    // Utilizing GC-Free In-Place Dual Quicksort on the output arrays directly
    dualQuickSort(meta, records, 0, n - 1)

    currentMeta = null; currentRecords = null; currentRouteTags = null
    nextMeta = null; nextRecords = null; nextRouteTags = null
  }

  def sort(meta: Array[Long], records: Array[Array[Byte]], Z: Int): Unit = {
    val n = meta.length
    if (n <= 1) return

    var bCount = 1
    while (bCount * Z < (n << 1)) { bCount <<= 1 }
    
    val levels = 31 - Integer.numberOfLeadingZeros(bCount)
    val networkSize = bCount * Z

    // 1. ORP Phase: We use random 'routeTags' to route elements through Butterfly Network.
    //    We MUST carry 'currentOrigKeys' and 'currentPayloads' along with the tag without modifying them.
    var currentMeta = new Array[Long](networkSize)
    var currentRecords = new Array[Array[Byte]](networkSize)
    var currentRouteTags = new Array[Int](networkSize)
    
    var nextMeta = new Array[Long](networkSize)
    var nextRecords = new Array[Array[Byte]](networkSize)
    var nextRouteTags = new Array[Int](networkSize)

    java.util.Arrays.fill(currentRouteTags, -1)
    java.util.Arrays.fill(nextRouteTags, -1)
    java.util.Arrays.fill(currentMeta, Long.MaxValue)

    val sharedDummyRecord = Array.emptyByteArray
    for (i <- 0 until networkSize) {
      currentRecords(i) = sharedDummyRecord
      nextRecords(i) = sharedDummyRecord
    }

    val bCountShift = Integer.numberOfTrailingZeros(bCount)
    val bCountMask = bCount - 1
    val rand = new java.util.SplittableRandom()

    for (i <- 0 until n) {
      val bucketIdx = i & bCountMask 
      val offset = i >> bCountShift  
      if (offset < Z) {
        val idx = bucketIdx * Z + offset
        currentMeta(idx) = meta(i)                   // Preserve packed meta
        currentRecords(idx) = records(i)             // Preserve records
        currentRouteTags(idx) = rand.nextInt(bCount) // Random tags for Butterfly routing
      }
    }

    var localA_meta = new Array[Long](Z)
    var localA_records = new Array[Array[Byte]](Z)
    var localA_routeTags = new Array[Int](Z)
    
    var localB_meta = new Array[Long](Z)
    var localB_records = new Array[Array[Byte]](Z)
    var localB_routeTags = new Array[Int](Z)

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
            val rTag = currentRouteTags(srcIdx)
            if (rTag != -1) { 
              if ((rTag & currentBitMask) == 0) {
                if (ptrA >= Z) throw new RuntimeException(s"Bucket Overflow at A! Level:$level")
                localA_meta(ptrA) = currentMeta(srcIdx)
                localA_records(ptrA) = currentRecords(srcIdx)
                localA_routeTags(ptrA) = rTag
                ptrA += 1
              } else {
                if (ptrB >= Z) throw new RuntimeException(s"Bucket Overflow at B! Level:$level")
                localB_meta(ptrB) = currentMeta(srcIdx)
                localB_records(ptrB) = currentRecords(srcIdx)
                localB_routeTags(ptrB) = rTag
                ptrB += 1
              }
            }
          }

          while (ptrA < Z) { localA_routeTags(ptrA) = -1; ptrA += 1 }
          while (ptrB < Z) { localB_routeTags(ptrB) = -1; ptrB += 1 }

          System.arraycopy(localA_meta, 0, nextMeta, idxA, Z)
          System.arraycopy(localA_records, 0, nextRecords, idxA, Z)
          System.arraycopy(localA_routeTags, 0, nextRouteTags, idxA, Z)
          
          System.arraycopy(localB_meta, 0, nextMeta, idxB, Z)
          System.arraycopy(localB_records, 0, nextRecords, idxB, Z)
          System.arraycopy(localB_routeTags, 0, nextRouteTags, idxB, Z)
        }
      }
      val tempM = currentMeta; currentMeta = nextMeta; nextMeta = tempM
      val tempR = currentRecords; currentRecords = nextRecords; nextRecords = tempR
      val tempT = currentRouteTags; currentRouteTags = nextRouteTags; nextRouteTags = tempT
    }

    localA_meta = null; localA_records = null; localA_routeTags = null
    localB_meta = null; localB_records = null; localB_routeTags = null

    // [NOTE] Local sorting simulated locally
    for (b <- 0 until bCount) {
      val baseIdx = b * Z
      val rand = new java.util.SplittableRandom() // Ensured rand is accessible
      for (i <- Z - 1 to 1 by -1) {
        val j = rand.nextInt(i + 1)
        val tempM = currentMeta(baseIdx + i); currentMeta(baseIdx + i) = currentMeta(baseIdx + j); currentMeta(baseIdx + j) = tempM
        val tempR = currentRecords(baseIdx + i); currentRecords(baseIdx + i) = currentRecords(baseIdx + j); currentRecords(baseIdx + j) = tempR
        val tempT = currentRouteTags(baseIdx + i); currentRouteTags(baseIdx + i) = currentRouteTags(baseIdx + j); currentRouteTags(baseIdx + j) = tempT
      }
    }

    // 2. Plaintext Sort Phase: The array's access pattern has been completely randomized by ORP.
    // Now we perform a deterministic QuickSort based on the ORIGINAL keys, which is perfectly oblivious.
    // We copy valid elements directly into the output arrays, and sort them IN-PLACE!
    var writeIdx = 0
    for (i <- 0 until networkSize) {
      if (currentRouteTags(i) != -1) {
        meta(writeIdx) = currentMeta(i)
        records(writeIdx) = currentRecords(i)
        writeIdx += 1
      }
    }
    
    // Utilizing GC-Free In-Place Dual Quicksort on the output arrays directly
    dualQuickSort(meta, records, 0, n - 1)

    currentMeta = null; currentRecords = null; currentRouteTags = null
    nextMeta = null; nextRecords = null; nextRouteTags = null
  }
  
  // High-performance, primitive-based, completely GC-Free In-place Quicksort
  def dualQuickSort(meta: Array[Long], records: Array[Array[String]], left: Int, right: Int): Unit = {
    var l = left
    var r = right
    val pivot = meta(l + (r - l) / 2)
    
    while (l <= r) {
      while (meta(l) < pivot) l += 1
      while (meta(r) > pivot) r -= 1
      
      if (l <= r) {
        val tempM = meta(l)
        meta(l) = meta(r)
        meta(r) = tempM
        
        val tempR = records(l)
        records(l) = records(r)
        records(r) = tempR
        
        l += 1
        r -= 1
      }
    }
    
    if (left < r) dualQuickSort(meta, records, left, r)
    if (l < right) dualQuickSort(meta, records, l, right)
  }

  def dualQuickSort(meta: Array[Long], records: Array[Array[Byte]], left: Int, right: Int): Unit = {
    var l = left
    var r = right
    val pivot = meta(l + (r - l) / 2)
    
    while (l <= r) {
      while (meta(l) < pivot) l += 1
      while (meta(r) > pivot) r -= 1
      
      if (l <= r) {
        val tempM = meta(l)
        meta(l) = meta(r)
        meta(r) = tempM
        
        val tempR = records(l)
        records(l) = records(r)
        records(r) = tempR
        
        l += 1
        r -= 1
      }
    }
    
    if (left < r) dualQuickSort(meta, records, left, r)
    if (l < right) dualQuickSort(meta, records, l, right)
  }
}
