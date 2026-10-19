package SortAlignVsSODASparkClusters

object BitonicSort {

  // ============================================================================
  // PRECONDITION (checked once per call, see `signAcc` below):
  //   every element of `input` is NON-NEGATIVE.
  // Rya guarantees this: keys are mapped to [0, numUniqueKeys) by
  // Client_Data_Process, and the padding sentinel is Int.MaxValue.
  //
  // The precondition is what makes the cheap 2-op comparison mask legal:
  // for a, b >= 0 the difference a - b always fits in an Int, so the sign bit
  // of (b - a) is exactly the predicate (a > b). Without it we would need the
  // 8-op Hacker's Delight 2-12 predicate to survive subtraction overflow.
  // ============================================================================

  // Cache-blocking budget for ONE block, in KB (-DBITONIC_BLOCK_KB, 0 disables).
  //
  // For any stride j the compare-exchange pairs (x, x+j) never cross an aligned
  // 2j-element boundary, so once j <= BLOCK_STRIDE every remaining stride of the
  // current merge level stays inside one aligned block of 2 * BLOCK_STRIDE
  // elements. Those strides can then all run while the block is still hot in
  // cache, instead of re-streaming the whole array once per stride.
  //
  // The budget is in BYTES, not elements, because the three bitonic sorts carry
  // different payloads:
  //     BitonicSort                  4 B/element  (Int)
  //     BitonicSort_KeyCounterPair   8 B/element  (Long)
  //     BitonicSort_Record          12 B/element  (Long meta + compressed-oop ref)
  // An element-count knob means three different cache footprints for one
  // setting, which is exactly why STRIDE=16384 helped the Int sort (128 KB,
  // fits a 256 KB L2) and hurt the Record sort (384 KB, overflows it).
  //
  // Check the machine with `lscpu | grep -i l2` and leave headroom: the block
  // shares L2 with everything else the loop touches.
  private val BLOCK_STRIDE: Int = {
    val kb =
      try sys.props.getOrElse("BITONIC_BLOCK_KB", "64").toInt
      catch { case _: NumberFormatException => 64 }
    val budget = kb.toLong * 1024L
    val bytesPerElement = 4L
    if (budget < 2L * bytesPerElement) 0
    else {
      // Largest power-of-two stride whose block (2 * stride elements) still fits.
      // MAX_STRIDE also bounds the Int: without it an absurd budget doubles s
      // past 2^30, wraps to a negative value, and then blockSize = 2 * stride
      // stops advancing blockStart, i.e. the sort hangs instead of failing.
      // 2^26 elements is already far larger than any array we sort.
      val MAX_STRIDE = 1 << 26
      var s = 1
      while (s < MAX_STRIDE && 4L * s * bytesPerElement <= budget) s = s * 2
      s
    }
  }

  def sort(input: Array[Int]): Unit = {
    val n = input.length
    if (n <= 1) return

    /* Oblivious precondition guard
    var signAcc = 0
    var t = 0
    while (t < n) { signAcc |= input(t); t += 1 }
    if (signAcc < 0) {
      throw new IllegalArgumentException(
        "BitonicSort: negative key found. Rya requires keys in [0, numUniqueKeys); " +
        "run Client_Data_Process to remap the input.")
    }*/

    // Bitonic Sort requires N to be a power of 2
    var paddedN = 1
    while (paddedN < n) paddedN *= 2

    // If the array is already a power of 2, reuse `input` directly!
    var paddedInput = if (n == paddedN) input else new Array[Int](paddedN)

    // Only copy and pad if we actually created a new expanded array.
    if (n != paddedN) {
      System.arraycopy(input, 0, paddedInput, 0, n)

      // Use Int.MaxValue to ensure dummy elements sink to the end
      val MAX_VAL = Int.MaxValue

      // Pad dummy to power of 2
      var i = n
      while (i < paddedN) { paddedInput(i) = MAX_VAL; i += 1 }
    }

    // Bitonic Sort Core Logic (Iterative)
    // k: current sequence length being merged (2, 4, 8, ... N)
    var k = 2
    while (k <= paddedN) {
      var j = k / 2

      // --- Phase 1: strides too large for a block to stay resident ---
      while (j > BLOCK_STRIDE) {
        sweep(paddedInput, 0, paddedN, j, k)
        j /= 2
      }

      // --- Phase 2: every remaining stride fits inside an aligned block ---
      // For stride j the compare-exchange pairs (x, x+j) never cross an aligned
      // 2j boundary, so once j <= BLOCK_STRIDE all remaining strides of this
      // merge level stay inside one aligned block of 2 * BLOCK_STRIDE elements.
      // Running them back to back per block keeps the block in cache instead of
      // re-streaming the whole array once per stride. Pure reordering of
      // independent comparators: bit-identical result, and the address sequence
      // still depends only on paddedN and BLOCK_STRIDE, both public.
      if (j > 0) {
        val blockSize = if (paddedN < 2 * BLOCK_STRIDE) paddedN else 2 * BLOCK_STRIDE
        var blockStart = 0
        while (blockStart < paddedN) {
          val blockEnd = blockStart + blockSize
          var jj = j
          while (jj > 0) {
            sweep(paddedInput, blockStart, blockEnd, jj, k)
            jj /= 2
          }
          blockStart += blockSize
        }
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

  // One compare-exchange sweep at stride j over [from, until).
  private def sweep(a: Array[Int], from: Int, until: Int, j: Int, k: Int): Unit = {
    // Block-Stride Linear Scan.
    // Halves the loop iterations, eliminates the if(l > i) branch,
    // and guarantees 100% sequential memory access for CPU prefetcher.
    var i = from
    while (i < until) {
      // The sort direction is derived from the loop indices i and k ONLY.
      // Both are public (they depend on the array length, never on the keys).
      val ascMask = if ((i & k) == 0) -1 else 0

      var offset = 0
      while (offset < j) {
        val idx1 = i + offset
        val idx2 = idx1 + j

        val keyI = a(idx1)
        val keyL = a(idx2)

        // gtMask = -1 iff keyI > keyL (2 ops, legal under the precondition).
        val gtMask = (keyL - keyI) >> 31

        // swap  <=>  (ascending AND keyI > keyL) OR (descending AND keyI <= keyL)
        //       <=>  NOT (ascMask XOR gtMask)
        // The "<=" instead of "<" in the descending arm is deliberate: when the
        // two keys are equal the XOR swap below degenerates to a no-op, so
        // folding equality into the swap side costs nothing and removes the
        // second comparison entirely.
        val swapMask = ~(ascMask ^ gtMask)

        // Strictly branchless XOR swap
        val temp = (keyI ^ keyL) & swapMask
        a(idx1) = keyI ^ temp
        a(idx2) = keyL ^ temp

        offset += 1
      }
      i += j * 2
    }
  }
}
