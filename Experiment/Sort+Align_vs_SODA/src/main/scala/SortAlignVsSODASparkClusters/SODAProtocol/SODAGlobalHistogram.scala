package SortAlignVsSODASparkClusters

import SODACommon._

// =================================================================================================
// NOT part of SODA; HIST_END=global, stage 3. SODA's aggregate ends with node j holding R_j, the counts
// of its home keys (Hash(key) mod N); flare neither gathers nor broadcasts them. The endpoint of
// HIST_END=global is the dense global histogram H[0..k) (index = key) on the trusted driver, which is
// where Sort+Align's treeAggregate ends as well (and what Rya's OALLOC needs, after a broadcast). The
// driver gathers the W lists R_j and runs `assemble`:
//
//   OMerge the W lists (each R_j is in key order, so they are W ascending runs; SODA's OMerge,
//   Sec. 4.1), then read the counts in order.
//
// No ODistribute is needed: k is the number of distinct keys and every key is in [0, k) (the runner
// checks it, as Rya's OHIST assumes it), so every key 0..k-1 occurs exactly once among the R_j and
// the merged list has key i at position i. The R_j hold only valid records (|R_j| = cnt_j), so the
// merged list has exactly k entries. The keys are distinct, so the result does not depend on the
// order of the W lists. Every index touched depends only on the public sizes |R_j|.
// =================================================================================================
object SODAGlobalHistogram {

  def assemble(lists: Array[Array[Long]], k: Int): Array[Int] = {
    val G = lists.map(_.length).sum
    require(G == k, s"the SODA outputs hold $G records, expected one per key (k = $k)")
    val merged = new Array[Long](G)
    val ends = new Array[Int](lists.length + 1)
    var off = 0
    var t = 0
    while (t < lists.length) {
      System.arraycopy(lists(t), 0, merged, off, lists(t).length)
      off += lists(t).length
      t += 1
      ends(t) = off
    }
    OSort.merge(merged, ends)                       // by key: every record is valid here
    val H = new Array[Int](G)
    var i = 0
    while (i < G) { H(i) = recCount(merged(i)); i += 1 }
    H
  }
}
