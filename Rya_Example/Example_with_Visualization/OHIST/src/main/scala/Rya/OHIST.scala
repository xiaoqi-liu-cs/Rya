package Rya

object OHIST {

  // ============================================================================
  // Replaced slow Float Math.log with fast hardware intrinsic
  @inline def getLogK(b: Int): Int = Integer.numberOfTrailingZeros(b)

  // Branchless Bit-reversal (Used in OLABEL)
  @inline def RevLex(idx: Int, log_k: Int): Int = Integer.reverse(idx) >>> (32 - log_k)

  // ============================================================================
  // Input: A list of n_w keys K_w ...
  // Output: A histogram H ...
  def runOHIST(rawData: Array[Int], batchSize: Int, globalKeys: Array[Int], metrics: RyaMetrics = null): Array[(Int, Int)] = {
    val numUniqueKeys = globalKeys.length
    
    // Output: A histogram H
    val globalH = new Array[Int](numUniqueKeys)

    // <<<< Removed rawData.grouped().zipWithIndex to prevent Iterator and GC overhead >>>>
    var startIndex = 0
    var batchIdx = 0
    val totalLength = rawData.length

    while (startIndex < totalLength) {
      val endIndex = math.min(startIndex + batchSize, totalLength)
      val currentBatchSize = endIndex - startIndex
      
      // Efficient manual array copy instead of Iterator allocation
      var partitionKw = new Array[Int](currentBatchSize)
      System.arraycopy(rawData, startIndex, partitionKw, 0, currentBatchSize)
      
      println(Console.MAGENTA + f"\n\n===================== Processing Batch #$batchIdx (Size: ${currentBatchSize}) =====================" + Console.RESET)

      // Compute k (Number of bins must be a power of 2 for the Butterfly network)
      var B = 1
      while (B < currentBatchSize) B <<= 1 // Bitwise shift
      if (B < 4) B = 4
      
      val log_k = getLogK(B)

      // ============================================================================
      // Line 3: Initialize bins B^0_0, ..., B^0_{k-1}
      // Struct-of-Arrays (SoA) Flattening. 
      // Replaces Array.fill(B)(new Bin()) to eradicate JVM GC pressure.
      // Size is 2*B because each logical Bin has CAPACITY = 2.
      // ============================================================================
      var currentKEY = Array.fill(2 * B)(-1)
      var currentCNT = new Array[Int](2 * B)
      var currentLABEL = new Array[Int](2 * B)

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
        currentKEY(0) = sortedL(0)
        currentCNT(0) = 1
        currentLABEL(0) = 0 // <0^{log k}>
      }

      // for i \in [1, |L| - 1] do
      for (i <- 1 until n) {
        val l_i = sortedL(i)
        val l_prev = sortedL(i - 1)
        
        // map same keys to the same output bin, else assign RevLex(i)
        // Branchless (oswap style) conditional assignment
        val isSame = if (l_i == l_prev) -1 else 0
        val inheritedLabel = currentLABEL((i - 1) << 1)
        val newLabel = RevLex(i, log_k)
        val label = (inheritedLabel & isSame) | (newLabel & ~isSame)
        
        // AddToBin(B^0_j, a_j, a_j.LABEL, 1) for all a_j \in K_w^{(i)}
        // Place into bin i, slot 0 (index: i * 2)
        val baseIdx = i << 1
        currentKEY(baseIdx) = l_i
        currentCNT(baseIdx) = 1
        currentLABEL(baseIdx) = label
      }
      if (metrics != null) metrics.olabelRestTime += (System.nanoTime() - tOlabelRestStart)

      // ================= [VISUALIZATION: OLABEL] =================
      println(Console.GREEN + s"  -> Step 2: OLABEL Complete. Initial assignments:" + Console.RESET)
      for (i <- 0 until n) {
        val baseIdx = i << 1
        val k = currentKEY(baseIdx)
        val l = currentLABEL(baseIdx)
        val lblBin = ("0" * log_k + l.toBinaryString).takeRight(log_k)
        println(f"      Index: $i%3d | Key: $k%5d | Label: $l%3d ($lblBin)")
      }
      println("  " + "-" * 60)
      // ===========================================================

      // release buffer
      sortedL = null 
      partitionKw = null

      // ============================================================================
      // B^*_1, ..., B^*_k := OBINSUM(B^0_1, ..., B^0_k)
      // OBINSUM & OCNT & AddToBin inlined.
      // ============================================================================
      // [TIME TRACKING ADDED: OBINSUM(OCNT)]
      val tObinsumStart = System.nanoTime()
      
      var nextKEY = new Array[Int](2 * B)
      var nextCNT = new Array[Int](2 * B)
      var nextLABEL = new Array[Int](2 * B)

      println(Console.YELLOW + f"  -> Step 3: OBINSUM Network (B=$B, Levels=$log_k, Capacity=2)..." + Console.RESET)

      // for l \in 0, ..., log_k - 1 do
      for (l <- 0 until log_k) {
        java.util.Arrays.fill(nextKEY, -1) 

        val pow2l = 1 << l
        val mask = ~(pow2l - 1) 

        val shiftAmount = log_k - 1 - l
        // Lifts bit `shiftAmount` of a label onto bit 31, so one arithmetic
        // right shift yields the destination mask AND both polarities.
        val upShift = 31 - shiftAmount

        // for j \in 0, ..., k/2 - 1 do
        for (j <- 0 until (B >> 1)) {
          // j' := floor(j / 2^l) * 2^l (Optimized with bitwise AND)
          val jPrime = j & mask 
          
          val idx0 = j + jPrime
          val idx1 = j + jPrime + pow2l

          val inBase0 = idx0 << 1
          val inBase1 = idx1 << 1
          val outBase0 = (j << 1) << 1        // Bin 2j
          val outBase1 = ((j << 1) + 1) << 1  // Bin 2j + 1

          // Read the 4 inputs into CPU registers
          val kA0 = currentKEY(inBase0);   val cA0 = currentCNT(inBase0);   val lA0 = currentLABEL(inBase0)
          val kA1 = currentKEY(inBase0+1); val cA1 = currentCNT(inBase0+1); val lA1 = currentLABEL(inBase0+1)
          val kB0 = currentKEY(inBase1);   val cB0 = currentCNT(inBase1);   val lB0 = currentLABEL(inBase1)
          val kB1 = currentKEY(inBase1+1); val cB1 = currentCNT(inBase1+1); val lB1 = currentLABEL(inBase1+1)

          // OCNT - branchless combination.
          // Sign-bit mask: -1 is the ONLY negative value a KEY can hold, so
          // "occupied" is exactly "non-negative". The key comparison still needs
          // the generic equality mask, since real keys are arbitrary.
          val realA0 = ~(kA0 >> 31)
          val realA1 = ~(kA1 >> 31)

          val d00 = kA0 ^ kB0; val e00 = ~((d00 | -d00) >> 31)
          val d01 = kA0 ^ kB1; val e01 = ~((d01 | -d01) >> 31)
          val d10 = kA1 ^ kB0; val e10 = ~((d10 | -d10) >> 31)
          val d11 = kA1 ^ kB1; val e11 = ~((d11 | -d11) >> 31)

          val matchA0_B0 = realA0 & e00
          val matchA0_B1 = realA0 & e01
          val matchA1_B0 = realA1 & e10
          val matchA1_B1 = realA1 & e11

          val final_cA0 = cA0 + (cB0 & matchA0_B0) + (cB1 & matchA0_B1)
          val final_cA1 = cA1 + (cB0 & matchA1_B0) + (cB1 & matchA1_B1)

          val surviveB0 = ~(matchA0_B0 | matchA1_B0)
          val surviveB1 = ~(matchA0_B1 | matchA1_B1)

          val final_kB0 = (kB0 & surviveB0) | ~surviveB0
          val final_kB1 = (kB1 & surviveB1) | ~surviveB1

          // AddToBin - exclusive prefix-OR selection network, replacing the
          // serial "insert into the first free slot" routine (oRoute).
          // Thm 5.1 caps a bin at 2 DISTINCT keys, and the OCNT merge above
          // already discarded merged candidates to -1, so at most 2 of the 4
          // candidates can target one output bin. Priority order A0, A1, B0',
          // B1' is preserved, and the result is bit-identical to oRoute.
          // Emitted ONE BIN AT A TIME to keep the live register set small.
          // This visualization copy routes THREE payloads (key, count, label);
          // the production copies carry no key array.
          val v0 = ~(kA0 >> 31)
          val v1 = ~(kA1 >> 31)
          val v2 = ~(final_kB0 >> 31)
          val v3 = ~(final_kB1 >> 31)

          // Destination sub-bin = bit `shiftAmount` of the LABEL.
          // hi = -1 iff that bit is 1, i.e. the item belongs to Bin 2j+1.
          val hi0 = (lA0 << upShift) >> 31
          val hi1 = (lA1 << upShift) >> 31
          val hi2 = (lB0 << upShift) >> 31
          val hi3 = (lB1 << upShift) >> 31

          // Selection masks for Bin 2j (the "low" side).
          var c0 = v0 & ~hi0
          var c1 = v1 & ~hi1
          var c2 = v2 & ~hi2
          var c3 = v3 & ~hi3

          // ---- Emit Bin 2j ----
          // Exclusive prefix-OR: occ_c = -1 iff a higher-priority candidate
          // already claimed slot 0 of this bin.
          var occ2 = c0 | c1
          var occ3 = occ2 | c2
          var t0 = c0
          var t1 = c1 & ~c0
          var t2 = c2 & ~occ2
          var t3 = c3 & ~occ3
          var u1 = c1 & c0
          var u2 = c2 & occ2
          var u3 = c3 & occ3
          var any0 = occ3 | c3
          var any1 = u1 | u2 | u3

          // An unclaimed slot must read back as key = -1, count = 0, label = 0,
          // which is what `| ~any*` (key) and the bare OR-reduce (count, label) give.
          nextKEY(outBase0)     = ((kA0 & t0) | (kA1 & t1) | (final_kB0 & t2) | (final_kB1 & t3)) | ~any0
          nextCNT(outBase0)     =  (final_cA0 & t0) | (final_cA1 & t1) | (cB0 & t2) | (cB1 & t3)
          nextLABEL(outBase0)   =  (lA0 & t0) | (lA1 & t1) | (lB0 & t2) | (lB1 & t3)
          nextKEY(outBase0+1)   = ((kA1 & u1) | (final_kB0 & u2) | (final_kB1 & u3)) | ~any1
          nextCNT(outBase0+1)   =  (final_cA1 & u1) | (cB0 & u2) | (cB1 & u3)
          nextLABEL(outBase0+1) =  (lA1 & u1) | (lB0 & u2) | (lB1 & u3)

          // ---- Emit Bin 2j+1 ----
          // The high-side mask is v & hi; since (v & ~hi) and (v & hi) partition
          // v, it is just v ^ c, so the low-side masks are recycled in place.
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

          nextKEY(outBase1)     = ((kA0 & t0) | (kA1 & t1) | (final_kB0 & t2) | (final_kB1 & t3)) | ~any0
          nextCNT(outBase1)     =  (final_cA0 & t0) | (final_cA1 & t1) | (cB0 & t2) | (cB1 & t3)
          nextLABEL(outBase1)   =  (lA0 & t0) | (lA1 & t1) | (lB0 & t2) | (lB1 & t3)
          nextKEY(outBase1+1)   = ((kA1 & u1) | (final_kB0 & u2) | (final_kB1 & u3)) | ~any1
          nextCNT(outBase1+1)   =  (final_cA1 & u1) | (cB0 & u2) | (cB1 & u3)
          nextLABEL(outBase1+1) =  (lA1 & u1) | (lB0 & u2) | (lB1 & u3)
        }

        // Swap pointers for next level
        val tempK = currentKEY; currentKEY = nextKEY; nextKEY = tempK
        val tempC = currentCNT; currentCNT = nextCNT; nextCNT = tempC
        val tempL = currentLABEL; currentLABEL = nextLABEL; nextLABEL = tempL

        // ================= [VISUALIZATION: OBINSUM LEVEL] =================
        println(s"\n      --- End of Level $l (Routing Bit Shifted) ---")
        for (j <- 0 until B) {
          val baseIdx = j << 1
          val k0 = currentKEY(baseIdx);   val c0 = currentCNT(baseIdx)
          val k1 = currentKEY(baseIdx+1); val c1 = currentCNT(baseIdx+1)
          val s0 = if (k0 != -1) f"($k0%d, $c0%d)" else "[   -   ]"
          val s1 = if (k1 != -1) f"($k1%d, $c1%d)" else "[   -   ]"
          println(f"      Bin $j%2d: $s0%-10s, $s1%-10s")
        }
        // ==================================================================
      }
      if (metrics != null) metrics.obinsumTime += (System.nanoTime() - tObinsumStart)

      // Clean up temporary network arrays
      nextKEY = null; nextCNT = null; nextLABEL = null

      // <<<< OALIGN ROUTING >>>>
      // ============================================================================
      // OALIGN Step (1): Scan output bins and create a temporary array with keys and counts.
      // ============================================================================
      val tOalignTotalStart = System.nanoTime()
      var tOalignOsortDuration = 0L
      var tOalignRevCompactDuration = 0L
      println(Console.CYAN + s"\n  -> Step 4: OALIGN Routing" + Console.RESET)

      // Real items' loc will be [0, k-1], sorting them to the front.
      var D_sort = new Array[Long](B)
      // We perform a single strictly branchless Linear Scan over the output bins.
      // Theorem 5.1 guarantees that at most 1 distinct key resides in the final bins, 
      // thus it will always be located in the first slot (Slot 0).
      for (j <- 0 until B) {
        // Direct read from Slot 0 (index: j * 2)
        val baseIdx = j << 1
        val k_star = currentKEY(baseIdx)
        val c_star = currentCNT(baseIdx)

        // Branchless check for Dummy: isReal = -1 if k_star != -1 else 0
        val isReal = if (k_star != -1) -1 else 0
        
        // If it's real, then Loc = k_star; if Dummy, Loc = Int.MaxValue
        val finalLoc = (k_star & isReal) | (Int.MaxValue & ~isReal)
        
        // If it's Dummy, force count to 0 temporarily for clean packaging
        val finalCount = (c_star & isReal) | (0 & ~isReal)
        
        // Pack format for OSORT: [32-bit loc] | [32-bit count]
        // key is exactly the Loc since we assume our input is [0, numUniqueKeys]
        D_sort(j) = (finalLoc.toLong << 32) | (finalCount & 0xFFFFFFFFL)
      }
      
      // Free Memory
      currentKEY = null; currentCNT = null; currentLABEL = null

      // ============================================================================
      // OALIGN Step (2): OSORT the array (real items sorted by key index, dummy at end) ([32-bit key] | [32-bit count])
      // ============================================================================
      val tOsortStart = System.nanoTime()
      OSORT_KeyCounterPair.runOSORT(D_sort)
      tOalignOsortDuration = System.nanoTime() - tOsortStart
      if (metrics != null) metrics.oalignOsortTime += tOalignOsortDuration

      // ================= [VISUALIZATION: OALIGN STEP 2] =================
      println(s"      --- (Step 2) Pre-Compact (After OSORT) ---")
      for (i <- 0 until B) {
         val pair = D_sort(i)
         val loc = (pair >>> 32).toInt
         if (loc != Int.MaxValue) {
           val count = pair.toInt
           println(f"      [$i%3d] REAL  -> TargetLoc: $loc%-4d Count: $count")
         } else {
           println(f"      [$i%3d] DUMMY -> [   -   ]")
         }
      }
      // ==================================================================

      // ============================================================================
      // OALIGN Step (3): Obliviously reverse-compact to canonical order ([32-bit count] | [32-bit loc])
      // ============================================================================
      var D_compact = new Array[Long](numUniqueKeys)
      for (i <- 0 until numUniqueKeys) {
        // <<<< Branchless repack to avoid CPU execution branch leaks >>>>
        val isWithinB = if (i < B) -1 else 0
        val safeIndex = i & isWithinB
        val pair = D_sort(safeIndex)
        
        val loc = (pair >>> 32).toInt
        val count = pair.toInt
        
        val isRealLoc = if (loc != Int.MaxValue) -1 else 0
        val isReal = isWithinB & isRealLoc
        
        // Reverse format: [32-bit count] | [32-bit loc]. Dummies must have count = -1
        val finalCount = (count & isReal) | (-1 & ~isReal)
        val finalLoc2 = (loc & isReal) | (0 & ~isReal)
        
        D_compact(i) = (finalCount.toLong << 32) | (finalLoc2 & 0xFFFFFFFFL)
      }
      
      // Free Memory
      D_sort = null

      val tRevCompactStart = System.nanoTime()
      ReverseOCompact.run(D_compact, numUniqueKeys)
      tOalignRevCompactDuration = System.nanoTime() - tRevCompactStart
      if (metrics != null) metrics.oalignRevCompactTime += tOalignRevCompactDuration

      // ================= [VISUALIZATION: OALIGN STEP 3] =================
      println(s"\n      --- (Step 3) Post-Compact (Expanded to Canonical Form) ---")
      for (i <- 0 until numUniqueKeys) {
         val pair = D_compact(i)
         val count = (pair >>> 32).toInt
         val loc = pair.toInt
         if (count != -1) println(f"      [$i%3d] REAL  -> Count: $count%-4d (Originally targeted: $loc)")
         else println(f"      [$i%3d] DUMMY -> [   -   ]")
      }
      // ==================================================================

      // ============================================================================
      // OALIGN Step (4): Scan reverse compacted array. Empty -> 0, else count.
      // ============================================================================
      val localH_i = new Array[Int](numUniqueKeys)
      
      for (i <- 0 until numUniqueKeys) {
        val pair = D_compact(i)
        val count = (pair >>> 32).toInt
        
        // <<<< Branchless conversion of Dummy(-1) to 0 >>>>
        val isReal = if (count != -1) -1 else 0
        localH_i(i) = (count & isReal) | (0 & ~isReal)
      }

      // Free Memory
      D_compact = null
      
      // Calculate RestTime using precise subtraction
      if (metrics != null) {
        val tOalignTotalDuration = System.nanoTime() - tOalignTotalStart
        metrics.oalignRestTime += (tOalignTotalDuration - tOalignOsortDuration - tOalignRevCompactDuration)
      }

      // ================= [VISUALIZATION: BATCH FINAL] =================
      println(Console.GREEN + f"\n  [Batch #$batchIdx Local Histogram Result]" + Console.RESET)
      for (j <- 0 until numUniqueKeys) {
        println(f"  -> GlobalKey: ${globalKeys(j)}%-6d | Count: ${localH_i(j)}")
      }
      println("----------------------------------------------------------")
      // ================================================================

      // ============================================================================
      // Set H[j] := \sum H^{(i)}[j]
      // ============================================================================
      for (j <- 0 until numUniqueKeys) {
        globalH(j) += localH_i(j)
      }
      
      // Update outer loop variables
      startIndex += batchSize
      batchIdx += 1
    } // End of Batches
    
    // Prepares the (Key, Count) array structure required by OALLOC. >>>>
    globalKeys.zip(globalH)
  }
}
