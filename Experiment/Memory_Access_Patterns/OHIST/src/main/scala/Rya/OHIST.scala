package Rya

object OHIST {

  // ============================================================================
  // CONVENTIONS USED THROUGHOUT THIS FILE
  //
  // 1. Branchless masks. No conditional jump ever depends on a key, a label
  //    or a count; the only branches are on public quantities (loop indices,
  //    batch size, numUniqueKeys), so time is key-distribution independent.
  //      (A) sign-bit, where -1 is the ONLY negative sentinel (labels, counts):
  //            dummy(x) = x >> 31          real(x) = ~(x >> 31)
  //      (B) generic equality, where the sentinel is not negative (raw keys,
  //          the Int.MaxValue padding):
  //            eq(a,b)  = ~(((a^b) | -(a^b)) >> 31)
  //    (A) is 1 op against 4 and sits on the OBINSUM routing critical path.
  //    Inside OBINSUM both masks are the 64-bit form (>> 63) because a bin slot
  //    is one packed Long; see convention 3.
  //
  // 2. Explicit `while` in the hot loops. build.sbt sets no scalacOptions, so
  //    `for (i <- a until b)` is NOT rewritten into a loop: it allocates a
  //    Range and calls foreach with a closure, pushing the body into a separate
  //    $anonfun$ method, which blocks loop-invariant hoisting and bounds-check
  //    elimination. Only the cold `l` loop over log_k levels stays a `for`.
  //
  // 3. A bin slot is ONE packed Long, [ 63..32 = LABEL | 31..0 = CNT ], not a
  //    pair of entries in parallel Int arrays (see DUMMY_BIN below). LABEL goes
  //    in the HIGH half, which is what makes the packing free rather than merely
  //    compact: the packed word's sign bit IS the label's sign bit, so mask (A)
  //    keeps its original cost, and lifting the destination bit to the sign bit
  //    reuses the very same upShift. The payoff is in AddToBin, where the
  //    selection network applies the SAME mask to LABEL and to CNT - one
  //    masked-OR on the packed word replaces two on the separate arrays, and
  //    every load brings both fields in on one cache line.
  //    Measured: OBINSUM 10.82 s -> 5.86 s at n = 2^26, k = 2^14.
  // ============================================================================

  // ============================================================================
  // Input: A list of n_w keys K_w ...
  // Output: A histogram H ...
  private final val DUMMY_BIN: Long = -1L << 32   // LABEL = -1, CNT = 0
  private final val CNT_MASK: Long = 0xFFFFFFFFL

  def runOHIST(rawData: Array[Int], batchSize: Int, globalKeys: Array[Int], metrics: RyaMetrics = null): Array[(Int, Int)] = {
    val numUniqueKeys = globalKeys.length
    
    // Output: A histogram H
    val globalH = new Array[Int](numUniqueKeys)

    var startIndex = 0
    val totalLength = rawData.length
    
    // Pre-allocate all large temporary arrays OUTSIDE the batch loop
    // This completely eliminates JVM GC pressure caused by allocating these massive arrays in every batch.
    val maxBatchSize = batchSize
    var maxB = 1
    while (maxB < maxBatchSize) maxB <<= 1
    if (maxB < 4) maxB = 4

    var preAllocPartitionKw = new Array[Int](maxB)
    // Two Long buffers replace the four Int buffers. Same bytes in total
    // (2 * 2B * 8 == 4 * 2B * 4), but half the number of live streams through
    // the butterfly and one indexed access per slot instead of two.
    var globalCurrentBIN = new Array[Long](2 * maxB)
    var globalNextBIN = new Array[Long](2 * maxB)
    var globalD_sort = new Array[Long](maxB)
    var globalD_compact = new Array[Long](numUniqueKeys)

    while (startIndex < totalLength) {
      val endIndex = math.min(startIndex + batchSize, totalLength)
      val currentBatchSize = endIndex - startIndex
      
      // Efficient manual array copy instead of Iterator allocation
      // Use preAllocPartitionKw directly, padded to maxB for strict timing obliviousness.
      // Keeping the buffer at exactly maxB (a power of 2) has a second effect:
      // BitonicSort then takes its `n == paddedN` path and never allocates or
      // copies a temporary array, so no batch can trigger an unscheduled GC.
      var partitionKw = preAllocPartitionKw
      System.arraycopy(rawData, startIndex, partitionKw, 0, currentBatchSize)
      if (currentBatchSize < maxB) {
        java.util.Arrays.fill(partitionKw, currentBatchSize, maxB, Int.MaxValue)
      }

      // Compute k (Number of bins must be a power of 2 for the Butterfly network)
      // B is deliberately FIXED at maxB for every batch, including a short trailing
      // one: the amount of work per batch must not depend on how many real records
      // it happens to carry. Do not derive B from currentBatchSize.
      val B = maxB
      // getLogK
      val log_k = java.lang.Integer.numberOfTrailingZeros(B)

      // ============================================================================
      // Line 3: Initialize bins B^0_0, ..., B^0_{k-1}
      // Struct-of-Arrays (SoA) Flattening. 
      // Replaces Array.fill(B)(new Bin()) to eradicate JVM GC pressure.
      // Size is 2*B because each logical Bin has CAPACITY = 2.
      // ============================================================================
      // Reuse global buffers instead of creating new ones
      var currentBIN = globalCurrentBIN

      // Fill only the used portion [0, 2*B) instead of allocating anew
      java.util.Arrays.fill(currentBIN, 0, 2 * B, DUMMY_BIN)

      // ============================================================================
      // K_w^{(i)} := OLABEL(K_w^{(i)})
      // ============================================================================
      // L := OSORT(L) /* obliviously sort the input list */
      
      // [TIME TRACKING ADDED: OLABEL-OSORT]
      val tOlabelOsortStart = System.nanoTime()
      var sortedL = OSORT.runOSORT(partitionKw)
      val tOlabelOsortEnd = System.nanoTime()
      if (metrics != null) metrics.olabelOsortTime += (tOlabelOsortEnd - tOlabelOsortStart)

      // [TIME TRACKING ADDED: OLABEL-Rest]
      val tOlabelRestStart = System.nanoTime()
      val n = sortedL.length
      
      // l0.LABEL := <0^{log k}> /* first item is assigned to first bin */
      if (n > 0) {
        currentBIN(0) = 1L  // LABEL = <0^{log k}> = 0, CNT = 1
      }

      // for i \in [1, |L| - 1] do
      var i = 1
      while (i < n) {
        val l_i = sortedL(i)
        val l_prev = sortedL(i - 1)
        
        // map same keys to the same output bin, else assign RevLex(i)
        // Branchless (oswap style) conditional assignment
        // equality check mask: ~((diff | -diff) >> 31)
        val diffIsSame = l_i ^ l_prev
        val isSame = ~((diffIsSame | -diffIsSame) >> 31)
        
        val inheritedLabel = (currentBIN((i - 1) << 1) >> 32).toInt
        
        // RevLex implementation
        val newLabel = java.lang.Integer.reverse(i) >>> (32 - log_k)
        val label = (inheritedLabel & isSame) | (newLabel & ~isSame)
        
        // AddToBin(B^0_j, a_j, a_j.LABEL, 1) for all a_j \in K_w^{(i)}
        val baseIdx = i << 1
        currentBIN(baseIdx) = (label.toLong << 32) | 1L
        i += 1
      }
      if (metrics != null) metrics.olabelRestTime += (System.nanoTime() - tOlabelRestStart)

      // ============================================================================
      // B^*_1, ..., B^*_k := OBINSUM(B^0_1, ..., B^0_k)
      // OBINSUM & OCNT & AddToBin inlined.
      // ============================================================================
      // [TIME TRACKING ADDED: OBINSUM(OCNT)]
      val tObinsumStart = System.nanoTime()
      
      // Reuse global network array
      var nextBIN = globalNextBIN

      // for l \in 0, ..., log_k - 1 do
      for (l <- 0 until log_k) {

        val pow2l = 1 << l
        // Mathematical simplification (1 bitwise op instead of 2)
        val mask = -1 << l
        val shiftAmount = log_k - 1 - l
        // Lifts bit `shiftAmount` of a label onto bit 31, so one arithmetic
        // right shift yields the destination mask AND both polarities.
        // log_k <= 30 for any realistic batch, so upShift is in [1, 31].
        val upShift = 31 - shiftAmount

        // for j \in 0, ..., k/2 - 1 do
        val halfB = B >> 1
        var j = 0
        while (j < halfB) {
          val jPrime = j & mask 
          
          val idx0 = j + jPrime
          val idx1 = j + jPrime + pow2l

          val inBase0 = idx0 << 1
          val inBase1 = idx1 << 1
          val outBase0 = (j << 1) << 1        // Bin 2j
          val outBase1 = ((j << 1) + 1) << 1  // Bin 2j + 1

          // Read the four candidate bin slots. One packed Long each, so four
          // indexed loads instead of eight, and LABEL and CNT always arrive together.
          val pA0 = currentBIN(inBase0)
          val pA1 = currentBIN(inBase0+1)
          val pB0 = currentBIN(inBase1)
          val pB1 = currentBIN(inBase1+1)

          // OCNT - 100% OBLIVIOUS COMBINATION (No branching, No timing leaks)
          // Two labels equal <=> Two keys equal.
          // Using strict bitwise '&' keeps the CPU pipeline completely full without misprediction stalls.
          // != -1 checks, via the sign-bit mask (convention A): -1 is the only
          // negative value a label can hold, and the label occupies the HIGH half,
          // so the packed word's own sign bit IS the dummy flag - same 2 ops.
          val realA0 = ~(pA0 >> 63)
          val realA1 = ~(pA1 >> 63)

          // equality checks on the LABEL half only (>>> 32 drops CNT)
          val diff00 = (pA0 ^ pB0) >>> 32
          val m00 = ~((diff00 | -diff00) >> 63)
          val diff01 = (pA0 ^ pB1) >>> 32
          val m01 = ~((diff01 | -diff01) >> 63)
          val diff10 = (pA1 ^ pB0) >>> 32
          val m10 = ~((diff10 | -diff10) >> 63)
          val diff11 = (pA1 ^ pB1) >>> 32
          val m11 = ~((diff11 | -diff11) >> 63)

          val matchA0_B0 = realA0 & m00
          val matchA0_B1 = realA0 & m01
          val matchA1_B0 = realA1 & m10
          val matchA1_B1 = realA1 & m11

          // Merge the counts IN PLACE in the low half. A bin's count never
          // exceeds the batch size B, so a sum of at most three of them stays
          // far below 2^31 and no carry can ever reach bit 32: the LABEL half is
          // provably untouched, which is what lets the merge run on the packed
          // word instead of on a separate CNT array.
          val final_pA0 = pA0 + ((pB0 & CNT_MASK) & matchA0_B0) + ((pB1 & CNT_MASK) & matchA0_B1)
          val final_pA1 = pA1 + ((pB0 & CNT_MASK) & matchA1_B0) + ((pB1 & CNT_MASK) & matchA1_B1)

          val surviveB0 = ~(matchA0_B0 | matchA1_B0)
          val surviveB1 = ~(matchA0_B1 | matchA1_B1)

          // Route the bin, discarding it to the dummy word if it was merged away.
          val final_pB0 = (pB0 & surviveB0) | (DUMMY_BIN & ~surviveB0)
          val final_pB1 = (pB1 & surviveB1) | (DUMMY_BIN & ~surviveB1)

          // AddToBin - exclusive prefix-OR selection network, replacing the
          // serial "insert into the first free slot" loop.
          // Thm 5.1 caps a bin at 2 DISTINCT keys, and the OCNT merge above
          // already discarded merged candidates to -1, so at most 2 of the 4
          // candidates can target one output bin. Priority order A0, A1, B0',
          // B1' is preserved.
          // Emitted ONE BIN AT A TIME: doing both bins as a single flat dataflow
          // keeps ~38 values live, far past the 15 usable x86-64 GPRs, so C2
          // spills and the cheap ALU ops become stack traffic. Splitting caps the
          // live set near 16; measured OBINSUM 10.19 s -> 6.84 s (-33%) at
          // n = 2^24, k = 2^20. Output is bit-identical either way.

          // Validity via the sign-bit mask (convention A)
          val v0 = ~(final_pA0 >> 63)
          val v1 = ~(final_pA1 >> 63)
          val v2 = ~(final_pB0 >> 63)
          val v3 = ~(final_pB1 >> 63)

          // Destination sub-bin = bit `shiftAmount` of the label.
          // hi = -1 (all ones) iff that bit is 1, i.e. the item belongs to
          // Bin 2j+1. Two ops, and it yields BOTH polarities (Bin 2j uses ~hi).
          // A dummy label (-1) yields hi = -1 here, but v = 0 masks it out.
          // In the packed word that label bit sits at 32 + shiftAmount, so
          // lifting it to the sign bit takes the SAME upShift as the unpacked
          // version: 63 - (32 + shiftAmount) == 31 - shiftAmount. CNT bits top
          // out at 31 + upShift <= 62, so they can never reach bit 63.
          val hi0 = (final_pA0 << upShift) >> 63
          val hi1 = (final_pA1 << upShift) >> 63
          val hi2 = (final_pB0 << upShift) >> 63
          val hi3 = (final_pB1 << upShift) >> 63

          // Selection masks for Bin 2j (the "low" side).
          var c0 = v0 & ~hi0
          var c1 = v1 & ~hi1
          var c2 = v2 & ~hi2
          var c3 = v3 & ~hi3

          // ---- Emit Bin 2j ----
          // Exclusive prefix-OR (depth 2): occ_c = -1 iff a higher-priority
          // candidate already claimed slot 0 of this bin.
          var occ2 = c0 | c1
          var occ3 = occ2 | c2
          // Slot-0 winners. Candidate 0 always finds slot 0 free.
          var t0 = c0
          var t1 = c1 & ~c0
          var t2 = c2 & ~occ2
          var t3 = c3 & ~occ3
          // Slot-1 winners (Theorem 5.1 caps this bin at 2 distinct keys).
          var u1 = c1 & c0
          var u2 = c2 & occ2
          var u3 = c3 & occ3
          var any0 = occ3 | c3
          var any1 = u1 | u2 | u3

          // ONE masked-OR now carries both fields: the selection masks were
          // always identical for LABEL and CNT, which is the whole reason the
          // packing pays. An unclaimed slot must read back as LABEL -1 / CNT 0,
          // i.e. exactly DUMMY_BIN, which the trailing term restores.
          nextBIN(outBase0) =
            ((final_pA0 & t0) | (final_pA1 & t1) | (final_pB0 & t2) | (final_pB1 & t3)) | (~any0 & DUMMY_BIN)
          nextBIN(outBase0 + 1) =
            ((final_pA1 & u1) | (final_pB0 & u2) | (final_pB1 & u3)) | (~any1 & DUMMY_BIN)

          // ---- Emit Bin 2j+1 ----
          // The high-side mask is v & hi. Since (v & ~hi) and (v & hi) partition
          // v, it is just v ^ c, so the low-side masks are recycled in place
          // instead of keeping a second set of four registers alive.
          c0 = v0 ^ c0
          c1 = v1 ^ c1
          c2 = v2 ^ c2
          c3 = v3 ^ c3

          occ2 = c0 | c1
          occ3 = occ2 | c2
          t0 = c0
          t1 = c1 & ~c0
          t2 = c2 & ~occ2
          t3 = c3 & ~occ3
          u1 = c1 & c0
          u2 = c2 & occ2
          u3 = c3 & occ3
          any0 = occ3 | c3
          any1 = u1 | u2 | u3

          // ONE masked-OR now carries both fields: the selection masks were
          // always identical for LABEL and CNT, which is the whole reason the
          // packing pays. An unclaimed slot must read back as LABEL -1 / CNT 0,
          // i.e. exactly DUMMY_BIN, which the trailing term restores.
          nextBIN(outBase1) =
            ((final_pA0 & t0) | (final_pA1 & t1) | (final_pB0 & t2) | (final_pB1 & t3)) | (~any0 & DUMMY_BIN)
          nextBIN(outBase1 + 1) =
            ((final_pA1 & u1) | (final_pB0 & u2) | (final_pB1 & u3)) | (~any1 & DUMMY_BIN)

          j += 1
        }

        // Swap pointers for next level (No allocations!)
        val tempBIN = currentBIN; currentBIN = nextBIN; nextBIN = tempBIN
      }
      if (metrics != null) metrics.obinsumTime += (System.nanoTime() - tObinsumStart)

      // <<<< OALIGN ROUTING >>>>
      // ============================================================================
      // OALIGN Step (1): Scan output bins and create a temporary array with keys and counts.
      // ============================================================================
      val tOalignTotalStart = System.nanoTime()
      var tOalignOsortDuration = 0L
      var tOalignRevCompactDuration = 0L

      // Reuse global D_sort buffer
      var D_sort = globalD_sort
      
      // We perform a single strictly branchless Linear Scan over the output bins.
      // Theorem 5.1 guarantees that at most 1 distinct key resides in the final bins, 
      // thus it will always be located in the first slot (Slot 0).
      // Real items' loc will be [0, k-1], sorting them to the front.
      var jBin = 0
      while (jBin < B) {
        // Direct read from Slot 0 (index: j * 2)
        val baseIdx = jBin << 1
        val p_star = currentBIN(baseIdx)
        val l_star = (p_star >> 32).toInt
        val c_star = (p_star & CNT_MASK).toInt

        // Branchless check for Dummy: isReal = -1 if l_star != -1 else 0
        // Sign-bit mask (convention A): -1 is the only negative label value.
        val isRealTag = ~(l_star >> 31)

        // We know final bin index `j` corresponds to an item with label `j`.
        // Since original label was RevLex(i), we reverse it back to get the original index `i`.
        // Then we extract the key from the sorted block directly, achieving zero routing cost!
        val originalIdx = java.lang.Integer.reverse(jBin) >>> (32 - log_k)
        val k_star = if (originalIdx < n) sortedL(originalIdx) else -1
        
        // Ensure index does not exceed real items length `n`. 
        // This branch is 100% oblivious as `originalIdx` solely depends on loop variable `j`, NOT data!
        val diffDummy = k_star ^ Int.MaxValue
        val isDummyKey = ~((diffDummy | -diffDummy) >> 31)
        
        val isReal = isRealTag & ~isDummyKey
        
        // If it's real, then Loc = k_star; if Dummy, Loc = Int.MaxValue
        val finalLoc = (k_star & isReal) | (Int.MaxValue & ~isReal)
        val finalCount = c_star & isReal
        
        // Pack format for OSORT: [32-bit loc] | [32-bit count]
        D_sort(jBin) = (finalLoc.toLong << 32) | (finalCount & 0xFFFFFFFFL)
        jBin += 1
      }
      
      // ============================================================================
      // OALIGN Step (2): OSORT the array (real items sorted by key index, dummy at end) ([32-bit key] | [32-bit count])
      // ============================================================================
      val tOsortStart = System.nanoTime()
      OSORT_KeyCounterPair.runOSORT(D_sort)
      tOalignOsortDuration = System.nanoTime() - tOsortStart
      if (metrics != null) metrics.oalignOsortTime += tOalignOsortDuration

      // ============================================================================
      // OALIGN Step (3): Obliviously reverse-compact to canonical order ([32-bit count] | [32-bit loc])
      // ============================================================================
      // Reuse global D_compact buffer
      var D_compact = globalD_compact

      // <<<< Branchless repack to avoid CPU execution branch leaks >>>>
      // B and numUniqueKeys are both PUBLIC, so the per-element `if (i < B)`
      // guard lifts into the loop bounds; past index B every slot was masked
      // to the same constant dummy anyway, so the tail becomes one fill.
      // With the default batchSize == numUniqueKeys the tail is empty.
      val repackLimit = if (B < numUniqueKeys) B else numUniqueKeys
      var iRepack = 0
      while (iRepack < repackLimit) {
        val pair = D_sort(iRepack)

        val loc = (pair >>> 32).toInt
        val count = pair.toInt

        // Int.MaxValue is positive, so the sign-bit shortcut does not apply
        // here; the generic equality mask (convention B) is still required.
        val diffLoc = loc ^ Int.MaxValue
        val isReal = (diffLoc | -diffLoc) >> 31

        // Reverse format: [32-bit count] | [32-bit loc]. Dummies must have count = -1
        val finalCount = (count & isReal) | ~isReal
        val finalLoc2 = loc & isReal

        D_compact(iRepack) = (finalCount.toLong << 32) | (finalLoc2 & 0xFFFFFFFFL)
        iRepack += 1
      }
      if (repackLimit < numUniqueKeys) {
        // count = -1, loc = 0
        java.util.Arrays.fill(D_compact, repackLimit, numUniqueKeys, 0xFFFFFFFF00000000L)
      }
      
      val tRevCompactStart = System.nanoTime()
      ReverseOCompact.run(D_compact, numUniqueKeys)
      tOalignRevCompactDuration = System.nanoTime() - tRevCompactStart
      if (metrics != null) metrics.oalignRevCompactTime += tOalignRevCompactDuration

      // ============================================================================
      // OALIGN Step (4): Scan reverse compacted array. Empty -> 0, else count.
      //                  Fused with H[j] := sum_i H^(i)[j].
      // ============================================================================
      var iScan = 0
      while (iScan < numUniqueKeys) {
        val count = (D_compact(iScan) >>> 32).toInt

        // Branchless conversion of Dummy(-1) to 0
        // Sign-bit mask (convention A): real counts are >= 0, dummies are -1.
        globalH(iScan) += count & ~(count >> 31)
        iScan += 1
      }

      // Calculate RestTime using precise subtraction
      if (metrics != null) {
        val tOalignTotalDuration = System.nanoTime() - tOalignTotalStart
        metrics.oalignRestTime += (tOalignTotalDuration - tOalignOsortDuration - tOalignRevCompactDuration)
      }
      
      // Update outer loop variables
      startIndex += batchSize
    } // End of Batches
    
    // Explicitly release all pre-allocated large buffers to JVM GC AFTER the loop
    preAllocPartitionKw = null
    globalCurrentBIN = null
    globalNextBIN = null
    globalD_sort = null
    globalD_compact = null
    
    // Prepares the (Key, Count) array structure required by OALLOC.
    globalKeys.zip(globalH)
  }
}
