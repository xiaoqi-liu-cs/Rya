package Opaque

object BucketObliviousSort_Strict_Record {

  private object OCOMPACT_Record {

    def oSwap(meta: Array[Long], records: Array[Array[String]], routeTags: Array[Int], M: Array[Int], i: Int, j: Int, b: Int): Unit = {
      // 1. Swap the primitive Long meta
      val metaI = meta(i)
      val metaJ = meta(j)
      val maskL = if (b == 1) -1L else 0L
      val tempL = metaI ^ metaJ
      meta(i) ^= tempL & maskL
      meta(j) ^= tempL & maskL
      
      // 2. Swap the routing tags
      val tagI = routeTags(i)
      val tagJ = routeTags(j)
      val maskT = if (b == 1) -1 else 0
      val tempT = tagI ^ tagJ
      routeTags(i) ^= tempT & maskT
      routeTags(j) ^= tempT & maskT

      // 3. Arr[String] Reference Swap for Records
      // Use a direct CMOV-style if-else structure to halve the number of array writes.
      // Note: Scala does not support the CMOV-based version of `oSwap` for Arr[String]. 
      // You may use C language to write a unique CMOV in a strict oblivious environment.
      val rI = records(i)
      val rJ = records(j)
      records(i) = if (b == 1) rJ else rI
      records(j) = if (b == 1) rI else rJ
      
      // 4. Swap the Marker array
      if (M != null) {
        val maskM = if (b == 1) -1 else 0
        val tempM = M(i) ^ M(j)
        M(i) ^= tempM & maskM
        M(j) ^= tempM & maskM
      }
    }

    def oSwap(meta: Array[Long], records: Array[Array[Byte]], routeTags: Array[Int], M: Array[Int], i: Int, j: Int, b: Int): Unit = {
      // 1. Swap the primitive Long meta
      val metaI = meta(i)
      val metaJ = meta(j)
      val maskL = if (b == 1) -1L else 0L
      val tempL = metaI ^ metaJ
      meta(i) ^= tempL & maskL
      meta(j) ^= tempL & maskL
      
      // 2. Swap the routing tags
      val tagI = routeTags(i)
      val tagJ = routeTags(j)
      val maskT = if (b == 1) -1 else 0
      val tempT = tagI ^ tagJ
      routeTags(i) ^= tempT & maskT
      routeTags(j) ^= tempT & maskT

      // 3. Arr[String] Reference Swap for Records
      // Use a direct CMOV-style if-else structure to halve the number of array writes.
      // Note: Scala does not support the CMOV-based version of `oSwap` for Arr[String]. 
      // You may use C language to write a unique CMOV in a strict oblivious environment.
      val rI = records(i)
      val rJ = records(j)
      records(i) = if (b == 1) rJ else rI
      records(j) = if (b == 1) rI else rJ
      
      // 4. Swap the Marker array
      if (M != null) {
        val maskM = if (b == 1) -1 else 0
        val tempM = M(i) ^ M(j)
        M(i) ^= tempM & maskM
        M(j) ^= tempM & maskM
      }
    }

    def run(meta: Array[Long], records: Array[Array[String]], routeTags: Array[Int], M: Array[Int], start: Int, n: Int): Unit = {
      if (n <= 1) return
      var n1 = 1
      while (n1 * 2 <= n) n1 *= 2
      val n2 = n - n1
      if (n2 == 0) { orOffCompact(meta, records, routeTags, M, start, n, 0); return }
      var m = 0
      for (i <- 0 until n2) m += M(start + i)
      run(meta, records, routeTags, M, start, n2)
      orOffCompact(meta, records, routeTags, M, start + n2, n1, n1 - n2 + m)
      for (i <- 0 until n2) {
        val b = if (i >= m) 1 else 0
        oSwap(meta, records, routeTags, M, start + i, start + i + n1, b)
      }
    }

    def run(meta: Array[Long], records: Array[Array[Byte]], routeTags: Array[Int], M: Array[Int], start: Int, n: Int): Unit = {
      if (n <= 1) return
      var n1 = 1
      while (n1 * 2 <= n) n1 *= 2
      val n2 = n - n1
      if (n2 == 0) { orOffCompact(meta, records, routeTags, M, start, n, 0); return }
      var m = 0
      for (i <- 0 until n2) m += M(start + i)
      run(meta, records, routeTags, M, start, n2)
      orOffCompact(meta, records, routeTags, M, start + n2, n1, n1 - n2 + m)
      for (i <- 0 until n2) {
        val b = if (i >= m) 1 else 0
        oSwap(meta, records, routeTags, M, start + i, start + i + n1, b)
      }
    }

    private def orOffCompact(meta: Array[Long], records: Array[Array[String]], routeTags: Array[Int], M: Array[Int], start: Int, n: Int, z: Int): Unit = {
      val actualZ = z % n
      var m = 0
      for (i <- 0 until n / 2) m += M(start + i)
      if (n == 2) {
        val b = ((1 - M(start)) * M(start + 1)) ^ actualZ
        oSwap(meta, records, routeTags, M, start, start + 1, b)
      } else if (n > 2) {
        val half = n / 2
        orOffCompact(meta, records, routeTags, M, start, half, actualZ % half)
        orOffCompact(meta, records, routeTags, M, start + half, half, (actualZ + m) % half)
        val s = (if (((actualZ % half) + m) >= half) 1 else 0) ^ (if (actualZ >= half) 1 else 0)
        for (i <- 0 until half) {
          val b = s ^ (if (i >= ((actualZ + m) % half)) 1 else 0)
          oSwap(meta, records, routeTags, M, start + i, start + i + half, b)
        }
      }
    }

    private def orOffCompact(meta: Array[Long], records: Array[Array[Byte]], routeTags: Array[Int], M: Array[Int], start: Int, n: Int, z: Int): Unit = {
      val actualZ = z % n
      var m = 0
      for (i <- 0 until n / 2) m += M(start + i)
      if (n == 2) {
        val b = ((1 - M(start)) * M(start + 1)) ^ actualZ
        oSwap(meta, records, routeTags, M, start, start + 1, b)
      } else if (n > 2) {
        val half = n / 2
        orOffCompact(meta, records, routeTags, M, start, half, actualZ % half)
        orOffCompact(meta, records, routeTags, M, start + half, half, (actualZ + m) % half)
        val s = (if (((actualZ % half) + m) >= half) 1 else 0) ^ (if (actualZ >= half) 1 else 0)
        for (i <- 0 until half) {
          val b = s ^ (if (i >= ((actualZ + m) % half)) 1 else 0)
          oSwap(meta, records, routeTags, M, start + i, start + i + half, b)
        }
      }
    }
  }

  private object OSHUFFLE_Record {
    def run(meta: Array[Long], records: Array[Array[String]], routeTags: Array[Int], start: Int, n: Int): Unit = {
      val M = new Array[Int](meta.length)
      runRecursive(meta, records, routeTags, M, start, n)
    }

    def run(meta: Array[Long], records: Array[Array[Byte]], routeTags: Array[Int], start: Int, n: Int): Unit = {
      val M = new Array[Int](meta.length)
      runRecursive(meta, records, routeTags, M, start, n)
    }
    
    private def runRecursive(meta: Array[Long], records: Array[Array[String]], routeTags: Array[Int], M: Array[Int], start: Int, n: Int): Unit = {
      if (n <= 1) return
      if (n == 2) {
        val b = scala.util.Random.nextInt(2)
        OCOMPACT_Record.oSwap(meta, records, routeTags, null, start, start + 1, b)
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
        OCOMPACT_Record.run(meta, records, routeTags, M, start, n)
        val mid = n / 2
        runRecursive(meta, records, routeTags, M, start, mid)
        runRecursive(meta, records, routeTags, M, start + mid, n - mid)
      }
    }

    private def runRecursive(meta: Array[Long], records: Array[Array[Byte]], routeTags: Array[Int], M: Array[Int], start: Int, n: Int): Unit = {
      if (n <= 1) return
      if (n == 2) {
        val b = scala.util.Random.nextInt(2)
        OCOMPACT_Record.oSwap(meta, records, routeTags, null, start, start + 1, b)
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
        OCOMPACT_Record.run(meta, records, routeTags, M, start, n)
        val mid = n / 2
        runRecursive(meta, records, routeTags, M, start, mid)
        runRecursive(meta, records, routeTags, M, start + mid, n - mid)
      }
    }
  }

  def sort(meta: Array[Long], records: Array[Array[String]], Z: Int): Unit = {
    val n = meta.length
    if (n <= 1) return

    var bCount = 1
    while (bCount * Z < 2 * n) { bCount *= 2 }
    val levels = 31 - Integer.numberOfLeadingZeros(bCount)
    val networkSize = bCount * Z

    // Use parallel SoA arrays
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
        currentMeta(idx) = meta(i)                   // Preserve real packed meta
        currentRecords(idx) = records(i)             // Preserve payload
        currentRouteTags(idx) = rand.nextInt(bCount) // Random route tag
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

    // Apply strict OCOMPACT and OSHUFFLE natively on the parallel SoA arrays
    var writeIdx = 0
    for (b <- 0 until bCount) {
      val baseIdx = b * Z
      
      val M = new Array[Int](networkSize)
      for (i <- 0 until Z) {
         M(baseIdx + i) = if (currentRouteTags(baseIdx + i) != -1) 1 else 0 
      }
      
      OCOMPACT_Record.run(currentMeta, currentRecords, currentRouteTags, M, baseIdx, Z)
      
      var r = 0
      for (i <- 0 until Z) {
        if (M(baseIdx + i) == 1) r += 1
      }
      
      OSHUFFLE_Record.run(currentMeta, currentRecords, currentRouteTags, baseIdx, r)
      
      // Pack locally validated items to final output tuples array based on routing success
      for (i <- 0 until r) {
        meta(writeIdx) = currentMeta(baseIdx + i)
        records(writeIdx) = currentRecords(baseIdx + i)
        writeIdx += 1
      }
    }

    BucketObliviousSort_Record.dualQuickSort(meta, records, 0, n - 1)
  }

  def sort(meta: Array[Long], records: Array[Array[Byte]], Z: Int): Unit = {
    val n = meta.length
    if (n <= 1) return

    var bCount = 1
    while (bCount * Z < 2 * n) { bCount *= 2 }
    val levels = 31 - Integer.numberOfLeadingZeros(bCount)
    val networkSize = bCount * Z

    // Use parallel SoA arrays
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
        currentMeta(idx) = meta(i)                   // Preserve real packed meta
        currentRecords(idx) = records(i)             // Preserve payload
        currentRouteTags(idx) = rand.nextInt(bCount) // Random route tag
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

    // Apply strict OCOMPACT and OSHUFFLE natively on the parallel SoA arrays
    var writeIdx = 0
    for (b <- 0 until bCount) {
      val baseIdx = b * Z
      
      val M = new Array[Int](networkSize)
      for (i <- 0 until Z) {
         M(baseIdx + i) = if (currentRouteTags(baseIdx + i) != -1) 1 else 0 
      }
      
      OCOMPACT_Record.run(currentMeta, currentRecords, currentRouteTags, M, baseIdx, Z)
      
      var r = 0
      for (i <- 0 until Z) {
        if (M(baseIdx + i) == 1) r += 1
      }
      
      OSHUFFLE_Record.run(currentMeta, currentRecords, currentRouteTags, baseIdx, r)
      
      // Pack locally validated items to final output tuples array based on routing success
      for (i <- 0 until r) {
        meta(writeIdx) = currentMeta(baseIdx + i)
        records(writeIdx) = currentRecords(baseIdx + i)
        writeIdx += 1
      }
    }

    BucketObliviousSort_Record.dualQuickSort(meta, records, 0, n - 1)
  }
}
