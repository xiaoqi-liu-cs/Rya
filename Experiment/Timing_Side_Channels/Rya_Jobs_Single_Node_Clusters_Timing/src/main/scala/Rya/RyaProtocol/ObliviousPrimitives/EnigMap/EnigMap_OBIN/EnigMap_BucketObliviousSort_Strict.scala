package Rya

object ORCOMPACT_ENIGMAP {
  @inline def oSwap(
      nodes: Array[ORAMNode], gs: Array[Int], isFillers: Array[Boolean], isDummies: Array[Boolean], priorities: Array[Int], tags: Array[Int], M: Array[Int], 
      i: Int, j: Int, b: Int): Unit = {
    
    val nI = nodes(i); val nJ = nodes(j)
    val gI = gs(i); val gJ = gs(j)
    val fI = isFillers(i); val fJ = isFillers(j)
    val dI = isDummies(i); val dJ = isDummies(j)
    val pI = priorities(i); val pJ = priorities(j)
    val tI = tags(i); val tJ = tags(j)
    
    if (b == 1) {
      nodes(i) = nJ; nodes(j) = nI
      gs(i) = gJ; gs(j) = gI
      isFillers(i) = fJ; isFillers(j) = fI
      isDummies(i) = dJ; isDummies(j) = dI
      priorities(i) = pJ; priorities(j) = pI
      tags(i) = tJ; tags(j) = tI
    } else {
      nodes(i) = nI; nodes(j) = nJ
      gs(i) = gI; gs(j) = gJ
      isFillers(i) = fI; isFillers(j) = fJ
      isDummies(i) = dI; isDummies(j) = dJ
      priorities(i) = pI; priorities(j) = pJ
      tags(i) = tI; tags(j) = tJ
    }
    
    if (M != null) {
      val mask = if (b == 1) -1 else 0
      val temp = M(i) ^ M(j)
      M(i) ^= temp & mask
      M(j) ^= temp & mask
    }
  }

  private def orOffCompact(nodes: Array[ORAMNode], gs: Array[Int], isFillers: Array[Boolean], isDummies: Array[Boolean], priorities: Array[Int], tags: Array[Int], M: Array[Int], start: Int, n: Int, z: Int): Unit = {
    val actualZ = z % n
    var m = 0
    val half = n / 2
    for (i <- 0 until half) m += M(start + i)

    if (n == 2) {
      val b = ((1 - M(start)) * M(start + 1)) ^ actualZ
      oSwap(nodes, gs, isFillers, isDummies, priorities, tags, M, start, start + 1, b)
    } else if (n > 2) {
      orOffCompact(nodes, gs, isFillers, isDummies, priorities, tags, M, start, half, actualZ % half)
      orOffCompact(nodes, gs, isFillers, isDummies, priorities, tags, M, start + half, half, (actualZ + m) % half)

      val s = (if (((actualZ % half) + m) >= half) 1 else 0) ^ (if (actualZ >= half) 1 else 0)
      for (i <- 0 until half) {
        val b = s ^ (if (i >= ((actualZ + m) % half)) 1 else 0)
        oSwap(nodes, gs, isFillers, isDummies, priorities, tags, M, start + i, start + i + half, b)
      }
    }
  }

  def run(nodes: Array[ORAMNode], gs: Array[Int], isFillers: Array[Boolean], isDummies: Array[Boolean], priorities: Array[Int], tags: Array[Int], M: Array[Int], start: Int, n: Int): Unit = {
    if (n <= 1) return
    var n1 = 1
    while (n1 * 2 <= n) n1 *= 2
    val n2 = n - n1

    if (n2 == 0) {
      orOffCompact(nodes, gs, isFillers, isDummies, priorities, tags, M, start, n, 0)
      return
    }
    var m = 0
    for (i <- 0 until n2) m += M(start + i)
    run(nodes, gs, isFillers, isDummies, priorities, tags, M, start, n2)
    orOffCompact(nodes, gs, isFillers, isDummies, priorities, tags, M, start + n2, n1, n1 - n2 + m)
    for (i <- 0 until n2) {
      val b = if (i >= m) 1 else 0
      oSwap(nodes, gs, isFillers, isDummies, priorities, tags, M, start + i, start + i + n1, b)
    }
  }
}

object ORSHUFFLE_ENIGMAP {
  private def markHalfInPlace(M: Array[Int], start: Int, n: Int): Unit = {
    var leftToMark = n / 2
    var totalLeft = n
    for (i <- 0 until n) {      
      val randomCoin = scala.util.Random.nextInt(totalLeft)
      val markElement = if (randomCoin >= totalLeft - leftToMark) 1 else 0
      M(start + i) = markElement
      leftToMark -= markElement
      totalLeft -= 1
    }
  }

  def run(nodes: Array[ORAMNode], gs: Array[Int], isFillers: Array[Boolean], isDummies: Array[Boolean], priorities: Array[Int], tags: Array[Int], start: Int, n: Int): Unit = {
    val M = new Array[Int](nodes.length)
    runRecursive(nodes, gs, isFillers, isDummies, priorities, tags, M, start, n)
  }

  private def runRecursive(nodes: Array[ORAMNode], gs: Array[Int], isFillers: Array[Boolean], isDummies: Array[Boolean], priorities: Array[Int], tags: Array[Int], M: Array[Int], start: Int, n: Int): Unit = {
    if (n <= 1) return
    if (n == 2) {
      val b = scala.util.Random.nextInt(2)
      ORCOMPACT_ENIGMAP.oSwap(nodes, gs, isFillers, isDummies, priorities, tags, null, start, start + 1, b)
    } else if (n > 2) {
      markHalfInPlace(M, start, n)
      ORCOMPACT_ENIGMAP.run(nodes, gs, isFillers, isDummies, priorities, tags, M, start, n)
      val mid = n / 2
      runRecursive(nodes, gs, isFillers, isDummies, priorities, tags, M, start, mid)
      runRecursive(nodes, gs, isFillers, isDummies, priorities, tags, M, start + mid, n - mid)
    }
  }
}

object EnigMap_BucketObliviousSort_Strict {

  private def finalQuickSort(nodes: Array[ORAMNode], gs: Array[Int], isFillers: Array[Boolean], isDummies: Array[Boolean], priorities: Array[Int], tags: Array[Int], low: Int, high: Int, cmpType: Int): Unit = {
    if (low >= high) return

    val pivotIdx = low + (high - low) / 2
    swapAll(nodes, gs, isFillers, isDummies, priorities, tags, low, pivotIdx)

    var lt = low
    var gt = high
    var i = low + 1

    while (i <= gt) {
      val cmp = EnigMap_OSORT.compare(gs, isFillers, priorities, tags, i, lt, cmpType)
      if (cmp < 0) {
        swapAll(nodes, gs, isFillers, isDummies, priorities, tags, lt, i)
        lt += 1
        i += 1
      } else if (cmp > 0) {
        swapAll(nodes, gs, isFillers, isDummies, priorities, tags, i, gt)
        gt -= 1
      } else {
        i += 1
      }
    }

    finalQuickSort(nodes, gs, isFillers, isDummies, priorities, tags, low, lt - 1, cmpType)
    finalQuickSort(nodes, gs, isFillers, isDummies, priorities, tags, gt + 1, high, cmpType)
  }

  @inline private def swapAll(nodes: Array[ORAMNode], gs: Array[Int], isFillers: Array[Boolean], isDummies: Array[Boolean], priorities: Array[Int], tags: Array[Int], i: Int, j: Int): Unit = {
    var tmpN = nodes(i); nodes(i) = nodes(j); nodes(j) = tmpN
    var tmpG = gs(i); gs(i) = gs(j); gs(j) = tmpG
    var tmpF = isFillers(i); isFillers(i) = isFillers(j); isFillers(j) = tmpF
    var tmpD = isDummies(i); isDummies(i) = isDummies(j); isDummies(j) = tmpD
    var tmpP = priorities(i); priorities(i) = priorities(j); priorities(j) = tmpP
    var tmpT = tags(i); tags(i) = tags(j); tags(j) = tmpT
  }

  def sort(nodes: Array[ORAMNode], gs: Array[Int], isFillers: Array[Boolean], isDummies: Array[Boolean], priorities: Array[Int], tags: Array[Int], Z: Int, cmpType: Int): Unit = {
    val n = nodes.length
    if (n <= 1) return

    var bCount = 1
    while (bCount * Z < 2 * n) { bCount *= 2 }
    val levels = 31 - Integer.numberOfLeadingZeros(bCount)
    val networkSize = bCount * Z

    var currRouteKeys = new Array[Int](networkSize); var nextRouteKeys = new Array[Int](networkSize)
    var currNodes = new Array[ORAMNode](networkSize); var nextNodes = new Array[ORAMNode](networkSize)
    var currGs = new Array[Int](networkSize); var nextGs = new Array[Int](networkSize)
    var currIsFillers = new Array[Boolean](networkSize); var nextIsFillers = new Array[Boolean](networkSize)
    var currIsDummies = new Array[Boolean](networkSize); var nextIsDummies = new Array[Boolean](networkSize)
    var currPrios = new Array[Int](networkSize); var nextPrios = new Array[Int](networkSize)
    var currTags = new Array[Int](networkSize); var nextTags = new Array[Int](networkSize)

    val dummyNode = ORAMNode.createDummy()
    java.util.Arrays.fill(currRouteKeys, -1)
    java.util.Arrays.fill(nextRouteKeys, -1)
    for(i <- 0 until networkSize) {
      currNodes(i) = dummyNode; nextNodes(i) = dummyNode
      currGs(i) = Int.MaxValue; nextGs(i) = Int.MaxValue
      currIsFillers(i) = false; nextIsFillers(i) = false
      currIsDummies(i) = true; nextIsDummies(i) = true
      currPrios(i) = -100; nextPrios(i) = -100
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
        currNodes(idx) = nodes(i); currGs(idx) = gs(i); currIsFillers(idx) = isFillers(i)
        currIsDummies(idx) = isDummies(i); currPrios(idx) = priorities(i); currTags(idx) = tags(i)
        currRouteKeys(idx) = rand.nextInt(bCount)
      }
    }

    var localA_rk = new Array[Int](Z); var localB_rk = new Array[Int](Z)
    var localA_n = new Array[ORAMNode](Z); var localB_n = new Array[ORAMNode](Z)
    var localA_g = new Array[Int](Z); var localB_g = new Array[Int](Z)
    var localA_f = new Array[Boolean](Z); var localB_f = new Array[Boolean](Z)
    var localA_d = new Array[Boolean](Z); var localB_d = new Array[Boolean](Z)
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

          var ptrA = 0; var ptrB = 0

          for (offset <- 0 until (2 * Z)) {
            val srcIdx = if (offset < Z) idxA + offset else idxB + offset - Z
            val rkey = currRouteKeys(srcIdx)
            
            if (rkey != -1) { 
              if ((rkey & currentBitMask) == 0) {
                localA_n(ptrA) = currNodes(srcIdx); localA_g(ptrA) = currGs(srcIdx); localA_f(ptrA) = currIsFillers(srcIdx)
                localA_d(ptrA) = currIsDummies(srcIdx); localA_p(ptrA) = currPrios(srcIdx); localA_t(ptrA) = currTags(srcIdx)
                localA_rk(ptrA) = rkey
                ptrA += 1
              } else {
                localB_n(ptrB) = currNodes(srcIdx); localB_g(ptrB) = currGs(srcIdx); localB_f(ptrB) = currIsFillers(srcIdx)
                localB_d(ptrB) = currIsDummies(srcIdx); localB_p(ptrB) = currPrios(srcIdx); localB_t(ptrB) = currTags(srcIdx)
                localB_rk(ptrB) = rkey
                ptrB += 1
              }
            }
          }

          while (ptrA < Z) { localA_rk(ptrA) = -1; localA_n(ptrA) = dummyNode; localA_g(ptrA) = Int.MaxValue; localA_f(ptrA) = false; localA_d(ptrA) = true; localA_p(ptrA) = -100; localA_t(ptrA) = 2; ptrA += 1 }
          while (ptrB < Z) { localB_rk(ptrB) = -1; localB_n(ptrB) = dummyNode; localB_g(ptrB) = Int.MaxValue; localB_f(ptrB) = false; localB_d(ptrB) = true; localB_p(ptrB) = -100; localB_t(ptrB) = 2; ptrB += 1 }

          System.arraycopy(localA_rk, 0, nextRouteKeys, idxA, Z); System.arraycopy(localB_rk, 0, nextRouteKeys, idxB, Z)
          System.arraycopy(localA_n, 0, nextNodes, idxA, Z); System.arraycopy(localB_n, 0, nextNodes, idxB, Z)
          System.arraycopy(localA_g, 0, nextGs, idxA, Z); System.arraycopy(localB_g, 0, nextGs, idxB, Z)
          System.arraycopy(localA_f, 0, nextIsFillers, idxA, Z); System.arraycopy(localB_f, 0, nextIsFillers, idxB, Z)
          System.arraycopy(localA_d, 0, nextIsDummies, idxA, Z); System.arraycopy(localB_d, 0, nextIsDummies, idxB, Z)
          System.arraycopy(localA_p, 0, nextPrios, idxA, Z); System.arraycopy(localB_p, 0, nextPrios, idxB, Z)
          System.arraycopy(localA_t, 0, nextTags, idxA, Z); System.arraycopy(localB_t, 0, nextTags, idxB, Z)
        }
      }
      val trk = currRouteKeys; currRouteKeys = nextRouteKeys; nextRouteKeys = trk
      val tn = currNodes; currNodes = nextNodes; nextNodes = tn
      val tg = currGs; currGs = nextGs; nextGs = tg
      val tf = currIsFillers; currIsFillers = nextIsFillers; nextIsFillers = tf
      val td = currIsDummies; currIsDummies = nextIsDummies; nextIsDummies = td
      val tp = currPrios; currPrios = nextPrios; nextPrios = tp
      val tt = currTags; currTags = nextTags; nextTags = tt
    }
    
    localA_rk = null; localB_rk = null; localA_n = null; localB_n = null; localA_g = null; localB_g = null
    localA_f = null; localB_f = null; localA_d = null; localB_d = null; localA_p = null; localB_p = null; localA_t = null; localB_t = null

    var M = new Array[Int](networkSize)
    for (i <- 0 until networkSize) { M(i) = if (currRouteKeys(i) != -1) 1 else 0 }
    
    var writeIdx = 0
    for (b <- 0 until bCount) {
      val baseIdx = b * Z
      ORCOMPACT_ENIGMAP.run(currNodes, currGs, currIsFillers, currIsDummies, currPrios, currTags, M, baseIdx, Z)
      var r = 0
      for (i <- 0 until Z) { if (M(baseIdx + i) == 1) r += 1 }
      ORSHUFFLE_ENIGMAP.run(currNodes, currGs, currIsFillers, currIsDummies, currPrios, currTags, baseIdx, r)
      for (i <- 0 until r) {
        nodes(writeIdx) = currNodes(baseIdx + i); gs(writeIdx) = currGs(baseIdx + i); isFillers(writeIdx) = currIsFillers(baseIdx + i)
        isDummies(writeIdx) = currIsDummies(baseIdx + i); priorities(writeIdx) = currPrios(baseIdx + i); tags(writeIdx) = currTags(baseIdx + i)
        writeIdx += 1
      }
    }
    M = null; currRouteKeys = null; nextRouteKeys = null; currNodes = null; nextNodes = null; currGs = null; nextGs = null;
    currIsFillers = null; nextIsFillers = null; currIsDummies = null; nextIsDummies = null;
    currPrios = null; nextPrios = null; currTags = null; nextTags = null

    finalQuickSort(nodes, gs, isFillers, isDummies, priorities, tags, 0, n - 1, cmpType)
  }
}
