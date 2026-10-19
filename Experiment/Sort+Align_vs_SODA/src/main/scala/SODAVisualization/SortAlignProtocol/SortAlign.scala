package SODAVisualization

import SODACommon.Phases

// ============================================================================
// COPY of Rya_Jobs/src/main/scala/Rya/RyaProtocol/SortAlign.scala (object SortAlign; HistogramMethod
// is not copied). Two changes, everything else is verbatim:
//   (1) the OSORT of step 1 calls OSort.sort (OSort.scala): with OSORT_IMPL=padded that is Rya's
//       BitonicSort, i.e. exactly Rya's OSORT.runOSORT with OSORT_ALGO=bitonic; OSORT_IMPL=recursive
//       uses the arbitrary-size bitonic sort instead.
//   (2) step timing for the breakdown: `ph.stop(slot)` after each step (Methods.SA_*).
// ============================================================================

// ============================================================================
// Sort+Align: offered as an ALTERNATIVE to OHIST.
//
// Instead of OHIST's per-batch OLABEL / OBINSUM / OALIGN pipeline, this sorts
// the WHOLE weaver partition once and then aligns:
//
//   1. OSORT over all n keys
//   2. Linear scan  -> (key, count) at the last position of each equal run
//   3. OALIGN
//
// WHEN TO USE WHICH (set OHIST_METHOD in the run script)
//   OHIST      costs 2 * O(n log^2 k) sorts + O(n log k) for OBINSUM.
//   Sort+Align costs 1 * O(n log^2 n) sort, independent of k.
// So OHIST wins while k is small relative to n, and Sort+Align takes over once
// k grows. The measured crossover is around k = 2^14..2^15 for n = 2^26..2^28.
//
// Branchless mask conventions, same as OHIST.scala:
//   (A) sign-bit, where -1 is the only negative sentinel:
//         real(x) = ~(x >> 31)
//   (B) generic equality, where the sentinel is not negative (Int.MaxValue):
//         neq(a,b) = ((a^b) | -(a^b)) >> 31
// ============================================================================
object SortAlign {

  def runSortAlign(rawData: Array[Int], numUniqueKeys: Int, ph: Phases): Array[Int] = {
    val n = rawData.length
    if (n == 0) return new Array[Int](numUniqueKeys)

    // ========================================================================
    // 1. Oblivious Sort over the ENTIRE partition.
    // OSORT sorts in place, so hand it a copy (deviation (b) above).
    // ========================================================================
    var sortedInput = rawData.clone()
    OSort.sort(sortedInput)                               // (1) OSORT.runOSORT, see the header
    ph.stop(Methods.SA_OSORT)                             // (2)
    Vis.saSorted(sortedInput)                                                                       // [VIS]

    // ========================================================================
    // 2. Linear scan to generate the Counter array (size n).
    // The last element of each run of equal keys carries (key, runLength);
    // every other slot is the dummy (-1, 0).
    // The `i == n - 1` half of the original test is on a PUBLIC index, so it is
    // peeled out of the loop instead of being masked; the remaining test is on
    // secret keys and becomes mask (B).
    // ========================================================================
    val counterKeys = new Array[Int](n)
    val counterCounts = new Array[Int](n)
    var tmpCount = 1

    var i = 0
    val nMinus1 = n - 1
    while (i < nMinus1) {
      val cur = sortedInput(i)
      val diff = cur ^ sortedInput(i + 1)
      // lastMask = -1 iff the next key differs, i.e. i ends a run.
      val lastMask = (diff | -diff) >> 31

      counterKeys(i) = (cur & lastMask) | ~lastMask      // -1 when not a run end
      counterCounts(i) = tmpCount & lastMask             //  0 when not a run end
      tmpCount = (1 & lastMask) | ((tmpCount + 1) & ~lastMask)
      i += 1
    }
    // The final element always ends its run.
    counterKeys(nMinus1) = sortedInput(nMinus1)
    counterCounts(nMinus1) = tmpCount

    sortedInput = null
    ph.stop(Methods.SA_SCAN)                              // (2)
    Vis.saScan(counterKeys, counterCounts)                                                          // [VIS]

    // ========================================================================
    // 3. OALIGN Step 1: pack for OCOMPACT as [32-bit loc | 32-bit count].
    // A real entry sorts to its own key index; a dummy sorts to the very end.
    // ========================================================================
    var D_sort = new Array[Long](n)
    val M_compact = new Array[Int](n)
    i = 0
    while (i < n) {
      val k = counterKeys(i)
      val isReal = ~(k >> 31)                            // mask (A)
      val finalLoc = (k & isReal) | (Int.MaxValue & ~isReal)
      D_sort(i) = (finalLoc.toLong << 32) | (counterCounts(i) & 0xFFFFFFFFL)
      M_compact(i) = isReal & 1                          // 1 for real, 0 for dummy
      i += 1
    }

    // ========================================================================
    // 3b. OALIGN Step 2: forward compaction.
    // The array is already ordered by the initial OSORT, so compacting the real
    // entries to the front is all that is needed.
    // ========================================================================
    Vis.saPacked(D_sort, M_compact)                                                                 // [VIS]
    OCompact.run(D_sort, M_compact, n)
    ph.stop(Methods.SA_OCOMPACT)                          // (2)
    Vis.saCompacted(D_sort, numUniqueKeys)                                                          // [VIS]

    // ========================================================================
    // 4. OALIGN Step 3: repack the front numUniqueKeys slots as
    // [32-bit count | 32-bit loc] and reverse-compact into canonical order.
    // Dummies must carry count = -1 so ReverseOCompact sinks them.
    // `i < n` guards the case numUniqueKeys > n; i and n are both PUBLIC.
    // ========================================================================
    var D_compact = new Array[Long](numUniqueKeys)
    i = 0
    while (i < numUniqueKeys) {
      val isWithinN = (i - n) >> 31                      // -1 iff i < n (public)
      val safeIndex = i & isWithinN
      val pair = D_sort(safeIndex)

      val loc = (pair >>> 32).toInt
      val count = pair.toInt

      val dLoc = loc ^ Int.MaxValue
      val isRealLoc = (dLoc | -dLoc) >> 31               // mask (B): loc != MaxValue
      val isReal = isWithinN & isRealLoc

      val finalCount = (count & isReal) | ~isReal        // -1 marks a dummy
      val finalLoc = loc & isReal
      D_compact(i) = (finalCount.toLong << 32) | (finalLoc & 0xFFFFFFFFL)
      i += 1
    }
    D_sort = null

    Vis.saRepacked(D_compact)                                                                       // [VIS]
    ReverseOCompact.run(D_compact, numUniqueKeys)
    Vis.saAligned(D_compact)                                                                        // [VIS]

    // ========================================================================
    // 5. OALIGN Step 4: extract the canonical histogram.
    // Slot i now holds the count for key i, or the dummy count -1.
    // ========================================================================
    val finalH = new Array[Int](numUniqueKeys)
    i = 0
    while (i < numUniqueKeys) {
      val count = (D_compact(i) >>> 32).toInt
      val isRealCount = ~(count >> 31)                   // mask (A)
      finalH(i) = count & isRealCount
      i += 1
    }
    D_compact = null
    ph.stop(Methods.SA_OALIGN)                            // (2)
    Vis.saExtracted(finalH)                                                                         // [VIS]

    // Only Arr[Counters] is enough, the loc of the counter is exactly the corresponding key!
    finalH
  }
}
