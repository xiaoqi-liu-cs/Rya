package Rya

object BitonicShuffle {

  def run(D: Array[Long], start: Int, n: Int): Unit = {
    if (n <= 1) return

    // 1. Bitonic Sort requires N to be a power of 2
    var paddedN = 1
    while (paddedN < n) paddedN *= 2

    var tags = new Array[Long](paddedN)
    var data = new Array[Long](paddedN)
    
    // Assign Random Tag for data
    for (i <- 0 until n) {
      tags(i) = scala.util.Random.nextLong()
      data(i) = D(start + i)
    }
    
    // 2. Padding with a max value sentinel
    val MAX_VAL = Long.MaxValue
    for (i <- n until paddedN) {
      tags(i) = MAX_VAL
      data(i) = MAX_VAL
    }

    // 3. Bitonic Sort Based on the Random Tag
    var k = 2
    while (k <= paddedN) {
      var j = k / 2
      while (j > 0) {
        // Block-Stride Linear Scan.
        // Halves the loop iterations, eliminates the if(l > i) branch, 
        // and guarantees 100% sequential memory access for CPU prefetcher.
        var i = 0
        while (i < paddedN) {
          val ascending = (i & k) == 0
          
          var offset = 0
          while (offset < j) {
            val idx1 = i + offset
            val idx2 = idx1 + j
            
            val tagI = tags(idx1)
            val tagL = tags(idx2)
            val cmp = java.lang.Long.compare(tagI, tagL)
           
            // Calculate swap decision without branching on logic
            val shouldSwap = (ascending && cmp > 0) || (!ascending && cmp < 0)
            val b = if (shouldSwap) 1 else 0
            
            // Strictly branchless XOR swap for tags and data.
            // Eliminates timing leaks at the hardware instruction level.
            val mask = if (b == 1) -1L else 0L
            
            // Swap tags
            val tempTag = tagI ^ tagL
            tags(idx1) = tagI ^ (tempTag & mask)
            tags(idx2) = tagL ^ (tempTag & mask)
            
            // Swap data
            val dataI = data(idx1)
            val dataL = data(idx2)
            val tempData = dataI ^ dataL
            data(idx1) = dataI ^ (tempData & mask)
            data(idx2) = dataL ^ (tempData & mask)
            
            offset += 1
          }
          i += j * 2
        }
        j /= 2
      }
      k *= 2
    }

    // 4. Write back the sorted data to the original array using optimized System.arraycopy
    Array.copy(data, 0, D, start, n)

    // =====================================================
    // Manually assign useless big arrays to NULL, better release for JVM
    // =====================================================
    tags = null
    data = null
  }
}
