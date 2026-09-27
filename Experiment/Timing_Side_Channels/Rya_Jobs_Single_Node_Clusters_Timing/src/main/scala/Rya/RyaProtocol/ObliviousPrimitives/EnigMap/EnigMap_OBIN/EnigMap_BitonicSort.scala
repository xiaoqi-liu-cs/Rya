package Rya

object EnigMap_BitonicSort {
  
  // >>> MODIFIED: [FLATTEN OPTIMIZATION] 
  // Inline multi-array swapping. Bypasses object swapping completely.
  @inline private def oSwap(
      nodes: Array[ORAMNode], gs: Array[Int], isFillers: Array[Boolean], 
      isDummies: Array[Boolean], priorities: Array[Int], tags: Array[Int],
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
  }

  // >>> MODIFIED: [FLATTEN OPTIMIZATION] 
  // Sort using parallel primitive arrays (Struct of Arrays) instead of object arrays.
  def sort(
      nodes: Array[ORAMNode], gs: Array[Int], isFillers: Array[Boolean], 
      isDummies: Array[Boolean], priorities: Array[Int], tags: Array[Int], 
      cmpType: Int): Unit = {
      
    val n = nodes.length
    if (n <= 1) return

    var paddedN = 1
    while (paddedN < n) paddedN *= 2

    var pNodes = nodes
    var pGs = gs
    var pIsFillers = isFillers
    var pIsDummies = isDummies
    var pPrios = priorities
    var pTags = tags

    if (paddedN > n) {
      pNodes = new Array[ORAMNode](paddedN)
      pGs = new Array[Int](paddedN)
      pIsFillers = new Array[Boolean](paddedN)
      pIsDummies = new Array[Boolean](paddedN)
      pPrios = new Array[Int](paddedN)
      pTags = new Array[Int](paddedN)

      System.arraycopy(nodes, 0, pNodes, 0, n)
      System.arraycopy(gs, 0, pGs, 0, n)
      System.arraycopy(isFillers, 0, pIsFillers, 0, n)
      System.arraycopy(isDummies, 0, pIsDummies, 0, n)
      System.arraycopy(priorities, 0, pPrios, 0, n)
      System.arraycopy(tags, 0, pTags, 0, n)

      val dummyNode = ORAMNode.createDummy()
      // Pad with dummy configurations
      for (i <- n until paddedN) {
        pNodes(i) = dummyNode
        pGs(i) = Int.MaxValue
        pIsFillers(i) = false
        pIsDummies(i) = true
        pPrios(i) = -100
        pTags(i) = 2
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
            
            var comparison = 0
            if (cmpType == 1) {
              val gDiff = pGs(i) - pGs(l)
              comparison = if (gDiff != 0) gDiff else pPrios(l) - pPrios(i)
            } else {
              val tDiff = pTags(i) - pTags(l)
              if (tDiff != 0) {
                comparison = tDiff
              } else if (pTags(i) == 1) {
                // Tag 1 (Overflow): REAL nodes (isFiller=false) BEFORE Fillers (isFiller=true)
                val iF = if (pIsFillers(i)) 1 else 0
                val lF = if (pIsFillers(l)) 1 else 0
                val fDiff = iF - lF
                comparison = if (fDiff != 0) fDiff else pGs(i) - pGs(l)
              } else {
                comparison = pGs(i) - pGs(l)
              }
            }
            
            val shouldSwap = (ascending && comparison > 0) || (!ascending && comparison < 0)
            val b = if (shouldSwap) 1 else 0
            oSwap(pNodes, pGs, pIsFillers, pIsDummies, pPrios, pTags, i, l, b)
          }
        }
        j /= 2
      }
      k *= 2
    }
    
    if (paddedN > n) {
      // Write back to original array (IN-PLACE)
      System.arraycopy(pNodes, 0, nodes, 0, n)
      System.arraycopy(pGs, 0, gs, 0, n)
      System.arraycopy(pIsFillers, 0, isFillers, 0, n)
      System.arraycopy(pIsDummies, 0, isDummies, 0, n)
      System.arraycopy(pPrios, 0, priorities, 0, n)
      System.arraycopy(pTags, 0, tags, 0, n)
      
      // Manually release the padded array for GC
      pNodes = null; pGs = null; pIsFillers = null; pIsDummies = null; pPrios = null; pTags = null
    }
  }
}
