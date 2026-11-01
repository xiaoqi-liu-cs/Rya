package Rya

// =================================================================================================
// OHIST without OALIGN: the local SAMPLED histogram of SAMPLING_METHOD = "ohist_without_oalign" (2026-10-26).
//
// Paper Sec. 5.4 (When Key Bounds Are Not Known), Phase 2:
//   (2) "Each weaver W_y runs steps 1 - 8 of OHIST, i.e., all the steps except for OALIGN with k = |L~_y|.
//        This produces an unordered histogram of the keys in L~ denoted by H~_y."
//   (3) the weavers concatenate the H~_y, OSORT the entries by key and scale the counts by 1/beta: that is
//       SampledHistogram.globalHistogram, the same for both SAMPLING_METHODs.
//
// Algorithm 4 (OHIST) lines 1 - 8, copied from OHIST.runOHIST (OHIST.scala as of 2026-10-26, unchanged):
//   L1     one partition: the weaver's sample, k = |L~_y| (its Bernoulli(BETA) sample size)
//   L3     bins B^0_0 .. B^0_{B-1}, B = k rounded up to a power of two (OBINSUM's butterfly), at least 4
//   L4     OLABEL (Algorithm 1): OSORT the sample, then the label scan
//   L5     AddToBin: item i goes to bin i with its label and count 1
//   L6     OBINSUM (Algorithm 2), with OCNT and AddToBin inlined
//   L7-8   L[t] := <B*_t.KEY[0], B*_t.CNT[0]>: OALIGN step (1)'s scan of slot 0 of the final bins
// The code of the OLABEL scan, of OBINSUM and of the slot-0 scan is OHIST's, unchanged (some of its comments
// are shortened). What differs, all on PUBLIC quantities:
//   * OLABEL's OSORT sorts exactly the |L~_y| sampled keys with the sort the caller passes in (SampledHistogram's:
//     the recursive bitonic sort when OSORT_ALGO = bitonic, as every sort of the sampled histogram). OHIST pads
//     its batch to B with Int.MaxValue keys before sorting; here the slots |L~_y| .. B-1 start as empty bins
//     (DUMMY_BIN). OHIST's padding keys only form one extra key, which its OALIGN step (1) discards.
//   * L7-8 emits L in leading-index order: entry i is bin RevLex(i), a public permutation of the bin order.
//     OLABEL gives a key the label RevLex(index of its first item), and that index is < |L~_y|, so the bins
//     RevLex(i) with i >= |L~_y| are always empty and are not emitted. L has |L~_y| entries; padTo, the length
//     of Sort+Count's local histogram, is |L~_y| as well (RyaProtocolSampling), so no dummy is appended.
//   * An entry is SampledHistogram's packed (key << 32 | count), dummy (Int.MaxValue, 0) = SampledHistogram.DUMMY:
//     exactly the D_sort format of OALIGN step (1).
//   * Not run: OALIGN's OSORT and ReverseOCompact (Algorithm 3); the global histogram sorts the concatenation.
// =================================================================================================
object OHISTWithoutOALIGN {

  private final val DUMMY_BIN: Long = -1L << 32   // LABEL = -1, CNT = 0 (OHIST)
  private final val CNT_MASK: Long = 0xFFFFFFFFL
  private final val DUMMY_ENTRY: Long = Int.MaxValue.toLong << 32   // = SampledHistogram.DUMMY

  /**
   * The unordered local histogram of `sample` (sorted in place), padded to `padTo` entries.
   * `sortInts` is the OSORT of OLABEL's line 1.
   */
  def localHistogram(sample: Array[Int], padTo: Int, sortInts: Array[Int] => Unit): Array[Long] = {
    val s = sample.length
    require(s <= padTo, s"sample of $s keys does not fit the public length $padTo")

    // ============================================================================
    // Line 1 + Line 3: one partition of k = s keys; B bins, B = k rounded up to a power of 2 (at least 4).
    // Size is 2*B because each logical Bin has CAPACITY = 2 (OHIST).
    // ============================================================================
    var B = 1
    while (B < s) B <<= 1
    if (B < 4) B = 4
    val log_k = java.lang.Integer.numberOfTrailingZeros(B)
    var currentBIN = new Array[Long](2 * B)
    java.util.Arrays.fill(currentBIN, DUMMY_BIN)

    // ============================================================================
    // Line 4: K_w^{(i)} := OLABEL(K_w^{(i)})
    // ============================================================================
    // L := OSORT(L) /* obliviously sort the input list */
    sortInts(sample)
    val sortedL = sample
    val n = s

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

      // Line 5: AddToBin(B^0_j, a_j, a_j.LABEL, 1) for all a_j \in K_w^{(i)}
      val baseIdx = i << 1
      currentBIN(baseIdx) = (label.toLong << 32) | 1L
      i += 1
    }

    // ============================================================================
    // Line 6: B^*_1, ..., B^*_k := OBINSUM(B^0_1, ..., B^0_k)
    // OBINSUM & OCNT & AddToBin inlined (OHIST, unchanged).
    // ============================================================================
    var nextBIN = new Array[Long](2 * B)

    // for l \in 0, ..., log_k - 1 do
    for (l <- 0 until log_k) {

      val pow2l = 1 << l
      val mask = -1 << l
      val shiftAmount = log_k - 1 - l
      // Lifts bit `shiftAmount` of a label onto bit 31, so one arithmetic
      // right shift yields the destination mask AND both polarities.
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

        val pA0 = currentBIN(inBase0)
        val pA1 = currentBIN(inBase0+1)
        val pB0 = currentBIN(inBase1)
        val pB1 = currentBIN(inBase1+1)

        // OCNT - two labels equal <=> two keys equal; sign bit of the packed word = dummy flag.
        val realA0 = ~(pA0 >> 63)
        val realA1 = ~(pA1 >> 63)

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

        // Merge the counts in place in the low half (no carry can reach the LABEL half).
        val final_pA0 = pA0 + ((pB0 & CNT_MASK) & matchA0_B0) + ((pB1 & CNT_MASK) & matchA0_B1)
        val final_pA1 = pA1 + ((pB0 & CNT_MASK) & matchA1_B0) + ((pB1 & CNT_MASK) & matchA1_B1)

        val surviveB0 = ~(matchA0_B0 | matchA1_B0)
        val surviveB1 = ~(matchA0_B1 | matchA1_B1)

        val final_pB0 = (pB0 & surviveB0) | (DUMMY_BIN & ~surviveB0)
        val final_pB1 = (pB1 & surviveB1) | (DUMMY_BIN & ~surviveB1)

        // AddToBin - exclusive prefix-OR selection network (Thm 5.1: at most 2 distinct keys per bin).
        val v0 = ~(final_pA0 >> 63)
        val v1 = ~(final_pA1 >> 63)
        val v2 = ~(final_pB0 >> 63)
        val v3 = ~(final_pB1 >> 63)

        // Destination sub-bin = bit `shiftAmount` of the label.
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

        nextBIN(outBase0) =
          ((final_pA0 & t0) | (final_pA1 & t1) | (final_pB0 & t2) | (final_pB1 & t3)) | (~any0 & DUMMY_BIN)
        nextBIN(outBase0 + 1) =
          ((final_pA1 & u1) | (final_pB0 & u2) | (final_pB1 & u3)) | (~any1 & DUMMY_BIN)

        // ---- Emit Bin 2j+1 ---- (high-side mask = v ^ c)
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

        nextBIN(outBase1) =
          ((final_pA0 & t0) | (final_pA1 & t1) | (final_pB0 & t2) | (final_pB1 & t3)) | (~any0 & DUMMY_BIN)
        nextBIN(outBase1 + 1) =
          ((final_pA1 & u1) | (final_pB0 & u2) | (final_pB1 & u3)) | (~any1 & DUMMY_BIN)

        j += 1
      }

      // Swap pointers for next level (No allocations!)
      val tempBIN = currentBIN; currentBIN = nextBIN; nextBIN = tempBIN
    }

    // ============================================================================
    // Lines 7 - 8: L[t] := <B*_t.KEY[0], B*_t.CNT[0]>, OALIGN step (1)'s scan of slot 0 (Thm 5.1: a final
    // bin holds at most one key). Entry i reads bin RevLex(i), i < s: the address depends on i only.
    // The key of bin RevLex(i) is the sorted item i, its leading item (OHIST: originalIdx -> sortedL).
    // ============================================================================
    val out = new Array[Long](padTo)
    i = 0
    while (i < n) {
      val jBin = java.lang.Integer.reverse(i) >>> (32 - log_k)
      val p_star = currentBIN(jBin << 1)
      val l_star = (p_star >> 32).toInt
      val c_star = (p_star & CNT_MASK).toInt

      // Branchless check for Dummy: isReal = -1 if l_star != -1 else 0 (sign-bit mask, as OHIST)
      val isReal = ~(l_star >> 31)
      val k_star = sortedL(i)

      // If it's real, then Loc = k_star; if Dummy, Loc = Int.MaxValue (OHIST's D_sort format)
      val finalLoc = (k_star & isReal) | (Int.MaxValue & ~isReal)
      val finalCount = c_star & isReal
      out(i) = (finalLoc.toLong << 32) | (finalCount & 0xFFFFFFFFL)
      i += 1
    }
    while (i < padTo) { out(i) = DUMMY_ENTRY; i += 1 }

    currentBIN = null
    nextBIN = null
    out
  }
}
