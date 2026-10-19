package SODAVisualization

// =================================================================================================
// SODA's ODistribute (SODA paper, Sec. 4.1): the "oblivious distribute" of Krastnikov et al.
// [PVLDB 13(11), 2020]. Given an array of which some elements are real, the others dummy, and the
// target location f(d_i) of every real element in ascending order with f(d_i) >= i, it moves every
// real element to its target location in O(n log n) time.
//
// Port of the authors' implementation, flare (branch oblivious_soda) enclave/src/obliv_comp/mod.rs,
// obliv_place, which BuildBuckets (Alg. 1 line 11) calls:
//
//   let mut len = 1usize << ((total_len as f64).log2().ceil() as u32 - 1);
//   while len >= 1 {
//       for i in (0..total_len - len).rev() {
//           let p = f(&data[i]);
//           if p >= i + len && p != pv { data.swap(i, i + len); }
//       }
//       len >>= 1;
//   }
//
// `pos` holds f: the target location of a real element, PAD (pv, the location of the padding value)
// for a dummy. The swap is a branchless masked swap (the paper converts every branch into cmov,
// Sec. 5); pos and payload move together. The swapped pairs depend only on the array length.
// =================================================================================================
object ODistribute {

  // pv: the location field of the padding value (MASK_BUCKET / MASK_LOC in flare).
  val PAD: Long = java.lang.Long.MAX_VALUE

  def run(pos: Array[Long], payload: Array[Long], totalLen: Int): Unit = {
    require(pos.length >= totalLen && payload.length >= totalLen, "ODistribute: arrays shorter than total_len")
    if (totalLen <= 1) return
    // ceil(log2(total_len)) for total_len >= 2
    val ceilLog2 = 32 - Integer.numberOfLeadingZeros(totalLen - 1)
    var len = 1 << (ceilLog2 - 1)
    Vis.odStart(pos, payload, totalLen, len)                                                        // [VIS]
    while (len >= 1) {
      var i = totalLen - len - 1
      while (i >= 0) {
        val p = pos(i)
        val ge = ~((p - (i + len).toLong) >> 63)       // -1 iff p >= i + len
        val d = p ^ PAD
        val notPad = (d | -d) >> 63                     // -1 iff p != pv
        val m = ge & notPad
        val j = i + len
        val q = pos(j)
        val t = (p ^ q) & m
        pos(i) = p ^ t
        pos(j) = q ^ t
        val x = payload(i)
        val y = payload(j)
        val tp = (x ^ y) & m
        payload(i) = x ^ tp
        payload(j) = y ^ tp
        i -= 1
      }
      Vis.odRound(len, pos, payload, totalLen)                                                      // [VIS]
      len >>>= 1
    }
  }
}
