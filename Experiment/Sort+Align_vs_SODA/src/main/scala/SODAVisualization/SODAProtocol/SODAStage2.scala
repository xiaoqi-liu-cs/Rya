package SODAVisualization

import SODACommon._
import SODAVersion._

// =================================================================================================
// Stage 2 of SODA's oblivious aggregate on one node (the "home" node), after the exchange. Input: the
// buckets this node received, one per sender, in any order. Output R: the node's home keys as valid
// count records in key order, |R| = cnt slots (cnt = the number of its home keys; SODA reveals it as
// output size).
//
// Every received bucket is one ascending run: BuildBuckets sorted it by (valid, key) and ODistribute
// placed the padding at its end (released code: sorted by (is_dummy, partid, key, is_valid)). The runs
// are combined with OMerge, SODA's primitive for "merge multiple sorted sequences" (Sec. 4.1), which is
// what the released stage 2 calls (SortHelper::new_with over the received sorted buckets).
//   paperStage2  Sec. 4.4 stage 2: OMerge of the received buckets, then "further aggregated through a
//                single scan"; Alg. 2 (OLocalFilter) removes the invalid records (Fig. 3, "filter").
//   codeStage2   obliv_agg_stage2: OMerge by (is_dummy, key, is_valid), scan with merge_combiners,
//                obliv_local_filter (should_remove_dummy = true)
// =================================================================================================
object SODAStage2 {

  // Concatenate the received buckets; returns the run boundaries for OMerge.
  private def concat(received: Array[Array[Long]], D: Array[Long], f: Long => Long): Array[Int] = {
    val ends = new Array[Int](received.length + 1)
    var off = 0
    var b = 0
    while (b < received.length) {
      val bk = received(b)
      var t = 0
      while (t < bk.length) { D(off + t) = f(bk(t)); t += 1 }
      off += bk.length
      b += 1
      ends(b) = off
    }
    ends
  }

  def paperStage2(received: Array[Array[Long]], k: Int, ph: Phases, countBound: Int): Array[Long] = {
    val D = new Array[Long](received.map(_.length).sum)
    val ends = concat(received, D, r => r)
    Vis.step10Received(received)                                                                    // [VIS]
    OSort.merge(D, ends); ph.stop(S2_OMERGE)                     // OMerge of the received buckets
    Vis.step11Merged(D, ends)                                                                       // [VIS]
    mergeScan(D); ph.stop(S2_SCAN)                               // single aggregation scan
    Vis.step12Scan(D)                                                                               // [VIS]
    val R = SODALocalFilter.chunked(D, k, countBound); ph.stop(A2_OLOCALFILTER)   // Alg. 2
    Vis.outputR(R)                                                                                  // [VIS]
    R
  }

  def codeStage2(received: Array[Array[Long]], k: Int, pk: Packer, ph: Phases, countBound: Int): Array[Long] = {
    val D = new Array[Long](received.map(_.length).sum)
    val ends = concat(received, D, x => pk.kv(pk.pkvRec(x)))     // key (is_dummy, key, is_valid)
    OSort.merge(D, ends); ph.stop(S2_OMERGE)                     // SortHelper::new_with(...).sort()
    var t = 0
    while (t < D.length) { D(t) = pk.pkvRec(D(t)); t += 1 }
    mergeScan(D); ph.stop(S2_SCAN)                               // scan with merge_combiners
    val R = SODALocalFilter.released(D, k, countBound); ph.stop(A2_OLOCALFILTER)  // should_remove_dummy = true
    R
  }
}
