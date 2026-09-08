package Rya

object BitonicSort {

  def sort(input: Array[Int]): Unit = {
    val n = input.length
    if (n <= 1) return
    
    // Bitonic Sort requires N to be a power of 2
    var paddedN = 1
    while (paddedN < n) paddedN *= 2

    // If the array is already a power of 2, reuse `input` directly!
    var paddedInput = if (n == paddedN) input else new Array[Int](paddedN)
    
    // Only copy and pad if we actually created a new expanded array.
    if (n != paddedN) {
      System.arraycopy(input, 0, paddedInput, 0, n)

      // Use Long.MaxValue to ensure dummy elements sink to the end
      val MAX_VAL = Int.MaxValue
      
      // Pad dummy to power of 2
      for (i <- n until paddedN) paddedInput(i) = MAX_VAL
    }
    
    // Bitonic Sort Core Logic (Iterative)
    // k: current sequence length being merged (2, 4, 8, ... N)
    var k = 2
    while (k <= paddedN) {
      // j: current comparison stride (k/2, k/4, ... 1)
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
            
            val keyI = paddedInput(idx1)
            val keyL = paddedInput(idx2)
            val cmp = java.lang.Integer.compare(keyI, keyL)
            
            // Calculate swap decision without branching on array assignment
            val shouldSwap = (ascending && cmp > 0) || (!ascending && cmp < 0)
            val b = if (shouldSwap) 1 else 0
            
            // Strictly branchless XOR swap
            val mask = if (b == 1) -1 else 0
            val temp = keyI ^ keyL
            paddedInput(idx1) = keyI ^ (temp & mask)
            paddedInput(idx2) = keyL ^ (temp & mask)
            
            offset += 1
          }
          i += j * 2
        }
        j /= 2
      }
      k *= 2
    }

    // Write sorted array back ONLY if a temporary array was created.
    if (n != paddedN) {
      System.arraycopy(paddedInput, 0, input, 0, n)
      
      // Free Memory
      paddedInput = null 
    }
  }
}
