package Rya

object BitonicSort_OBIN {
  // Inline multi-array swapping. Bypasses object swapping completely.
  @inline private def oSwap(
      keys: Array[Int], counts: Array[Int], gs: Array[Int], priorities: Array[Int], tags: Array[Int],
      i: Int, j: Int, b: Int): Unit = {
    
    val kI = keys(i); val kJ = keys(j)
    val cI = counts(i); val cJ = counts(j)
    val gI = gs(i); val gJ = gs(j)
    val pI = priorities(i); val pJ = priorities(j)
    val tI = tags(i); val tJ = tags(j)
    
    if (b == 1) {
      keys(i) = kJ; keys(j) = kI
      counts(i) = cJ; counts(j) = cI
      gs(i) = gJ; gs(j) = gI
      priorities(i) = pJ; priorities(j) = pI
      tags(i) = tJ; tags(j) = tI
    } else {
      keys(i) = kI; keys(j) = kJ
      counts(i) = cI; counts(j) = cJ
      gs(i) = gI; gs(j) = gJ
      priorities(i) = pI; priorities(j) = pJ
      tags(i) = tI; tags(j) = tJ
    }
  }

def sort(keys: Array[Int], counts: Array[Int], gs: Array[Int], priorities: Array[Int], tags: Array[Int], cmpType: Int): Unit = {
    val n = keys.length
    if (n <= 1) return

    var paddedN = 1
    while (paddedN < n) paddedN *= 2

    var pKeys = keys
    var pCounts = counts
    var pGs = gs
    var pPrios = priorities
    var pTags = tags

    if (paddedN > n) {
      pKeys = new Array[Int](paddedN)
      pCounts = new Array[Int](paddedN)
      pGs = new Array[Int](paddedN)
      pPrios = new Array[Int](paddedN)
      pTags = new Array[Int](paddedN)

      System.arraycopy(keys, 0, pKeys, 0, n)
      System.arraycopy(counts, 0, pCounts, 0, n)
      System.arraycopy(gs, 0, pGs, 0, n)
      System.arraycopy(priorities, 0, pPrios, 0, n)
      System.arraycopy(tags, 0, pTags, 0, n)

      // Pad with dummy configurations
      for (i <- n until paddedN) {
        pKeys(i) = -1; pCounts(i) = 0; pGs(i) = Int.MaxValue; pPrios(i) = -100; pTags(i) = 2
      }
    }

    var k = 2
    while (k <= paddedN) {
      var j = k / 2
      while (j > 0) {
        for (i <- 0 until paddedN) {
          val l = i ^ j 
          if (l > i) {
            val ascending = (i & k) == 0
            val comparison = OSORT_OBIN.compare(pGs, pPrios, pTags, i, l, cmpType)
            val shouldSwap = (ascending && comparison > 0) || (!ascending && comparison < 0)
            val b = if (shouldSwap) 1 else 0
            oSwap(pKeys, pCounts, pGs, pPrios, pTags, i, l, b)
          }
        }
        j /= 2
      }
      k *= 2
    }
    
    if (paddedN > n) {
      // Write back to original array (IN-PLACE)
      System.arraycopy(pKeys, 0, keys, 0, n)
      System.arraycopy(pCounts, 0, counts, 0, n)
      System.arraycopy(pGs, 0, gs, 0, n)
      System.arraycopy(pPrios, 0, priorities, 0, n)
      System.arraycopy(pTags, 0, tags, 0, n)
      
      // =====================================================
      // Manually release the padded array for GC
      // =====================================================
      pKeys = null; pCounts = null; pGs = null; pPrios = null; pTags = null
    }
  }
}
