package SODAVisualization

import SODACommon._
import SODAVersion._

// =================================================================================================
// Stage 1 of SODA's oblivious aggregate (COUNT) on one sender, for N output nodes.
//   paperStage1  SODA paper: Alg. 3 (Oblivious Aggregate: Stage 1) lines 1-8, then Alg. 1
//                (BuildBuckets) lines 2-12
//   codeStage1   released code (flare, branch oblivious_soda): obliv_agg_presort + obliv_agg_stage1
// Both return the N buckets to send, bucket j to node j. Every OSort is SODA's arbitrary-size bitonic
// sort (OSort.scala) and ODistribute is Krastnikov et al.'s (ODistribute.scala), as the paper states.
// Step times go to the slots of SODAVersion.STEPS (named by the paper's algorithm lines).
// =================================================================================================

// Bit layout for the multi-partition sort keys (all widths are public).
final class Packer(val bBits: Int, val kBits: Int, val cBits: Int) {
  require(bBits + 1 + kBits + 1 + cBits <= 63, "sort key does not fit in 63 bits")
  private val kMask = (1L << kBits) - 1
  private val cMask = (1L << cBits) - 1
  // (bucket, invalid, key, count): SODA paper, Alg. 1 line 3
  @inline def bik(bucket: Long, r: Long): Long =
    (bucket << (1 + kBits + cBits)) | ((1L - recValid(r)) << (kBits + cBits)) |
    ((recKey(r).toLong & kMask) << cBits) | (recCount(r).toLong & cMask)
  @inline def bikBucket(x: Long): Int = (x >>> (1 + kBits + cBits)).toInt
  @inline def bikRec(x: Long): Long = {
    val invalid = (x >>> (kBits + cBits)) & 1L
    rec(((x >>> cBits) & kMask).toInt, (x & cMask).toInt, valid = true) | (INVALID_BIT & -invalid)
  }
  // (part, key, valid, count): released code, stage-1 sort (is_dummy = 0 here)
  @inline def pkv(part: Long, r: Long): Long =
    (part << (kBits + 1 + cBits)) | ((recKey(r).toLong & kMask) << (1 + cBits)) |
    (recValid(r) << cBits) | (recCount(r).toLong & cMask)
  @inline def pkvPart(x: Long): Int = (x >>> (kBits + 1 + cBits)).toInt
  @inline def pkvRec(x: Long): Long = {
    val valid = (x >>> cBits) & 1L
    rec(((x >>> (1 + cBits)) & kMask).toInt, (x & cMask).toInt, valid = true) | (INVALID_BIT & (valid - 1L))
  }
  // (key, valid, count): released code, stage-2 sort
  @inline def kv(r: Long): Long = pkv(0L, r)
}

object SODAStage1 {
  val K_PAD = 20.0    // the padding parameter k of Alg. 1 line 2 (Sec. 4.2: "In SODA we set k = 20")
  private def bits(x: Long): Int = 64 - java.lang.Long.numberOfLeadingZeros(math.max(x, 1L))
  def packer(N: Int, k: Int, nTotal: Int) = new Packer(bits(N.toLong - 1), bits(k.toLong - 1), bits(nTotal.toLong))

  // Bucket of each record (Alg. 3 lines 5-7): Hash(key) for valid, Hash(key || nonce) for invalid.
  def bucketOf(r: Long, nonce: Long, N: Int): Long = {
    val vMask = -recValid(r)
    val key = recKey(r).toLong
    val h = (mix64(key) & vMask) | (mix64(key ^ (nonce * 0x9E3779B97F4A7C15L)) & ~vMask)
    java.lang.Long.remainderUnsigned(h, N.toLong)
  }

  // Bucket a real key is sent to (its home node).
  def homeOf(key: Int, N: Int): Int = java.lang.Long.remainderUnsigned(mix64(key.toLong), N.toLong).toInt

  // ------------------------- PAPER, stage 1 -------------------------
  // Returns the N buckets (record layout of SODACommon), each of size l.
  def paperStage1(keys: Array[Int], N: Int, pk: Packer, ph: Phases): Array[Array[Long]] = {
    val n = keys.length
    // ----- Alg. 3: Oblivious Aggregate, Stage 1 -----
    osortKeys(keys); ph.stop(A3_OSORT)                           // L1: OSort(P, _.key)
    Vis.step1Sorted(keys)                                                                           // [VIS]
    val recs = countScan(keys); ph.stop(A3_SCAN)                 // L2: aggregate with a sequential scan
    Vis.step2Scan(recs)                                                                             // [VIS]
    val data = new Array[Long](n)                                // L3-8: nonce = index, bucket ids
    var i = 0
    while (i < n) { data(i) = pk.bik(bucketOf(recs(i), i, N), recs(i)); i += 1 }
    ph.stop(A3_BUCKET)
    Vis.step3Buckets(data, pk, N)                                                                   // [VIS]
    // ----- Alg. 1: BuildBuckets(P, N) (Alg. 3 line 9) -----
    val l = math.ceil(n.toDouble / N + K_PAD * math.sqrt(n.toDouble / N)).toInt   // L2
    Vis.step4L(n, N, K_PAD, l, data, pk)                                                            // [VIS]
    OSort.sort(data); ph.stop(A1_OSORT)                          // L3: OSort(P, (bucket, valid, key))
    Vis.step5Sorted(data, pk)                                                                       // [VIS]
    val L = l * N
    val pos = new Array[Long](L)
    val payload = new Array[Long](L)
    var b = -1L
    var p = -1L
    i = 0
    while (i < n) {                                              // L4-9: location in the bucket (cmov)
      val bCur = pk.bikBucket(data(i)).toLong
      val d = bCur ^ b
      val c = (d | -d) >> 63                                     // L6: -1 iff new bucket
      b = bCur                                                   // L7
      p = ((l.toLong * b) & c) | (p & ~c)                        // L8: cmov(c, p, l * b)
      // a bucket that overflows its l slots makes the run fail (Sec. 4.2: re-run the program)
      if (p >= l.toLong * (b + 1)) throw new IllegalStateException("bucket overflow")
      pos(i) = p                                                 // L9: r.pos = p; p = p + 1
      payload(i) = pk.bikRec(data(i))
      p += 1
      i += 1
    }
    Vis.step6Positions(pos, payload, n, l)                                                          // [VIS]
    while (i < L) { pos(i) = ODistribute.PAD; payload(i) = PAD_REC; i += 1 }   // L10: pad P to l * N
    ph.stop(A1_POS_PAD)
    Vis.step7Padded(n, L)                                                                           // [VIS]
    ODistribute.run(pos, payload, L); ph.stop(A1_ODISTRIBUTE)    // L11: ODistribute(P, _.pos)
    Vis.step8Distributed(pos, payload, l, N)                                                        // [VIS]
    Vis.step9Chunks(l, N)                                                                           // [VIS]
    Array.tabulate(N)(j => java.util.Arrays.copyOfRange(payload, j * l, (j + 1) * l))   // L12: chunk
  }

  // obliv_comp::calc(k, n); with one output partition it returns n.
  def calc(nOut: Int, n0: Int): Int = {
    if (nOut == 1) return n0
    val n = math.max(nOut, n0).toDouble
    val k = nOut.toDouble
    val tmp = (math.log(k) - 0.5 * math.log(math.log(k))) * k / n
    var x = tmp
    var d = tmp
    for (_ <- 0 until 10) {
      if ((1.0 + x - d) * math.log(1.0 + x - d) - x + d > tmp) x -= d
      d /= 2.0
    }
    math.ceil((1.0 + x) * n / k + math.sqrt(0.5 * n / (k * math.log(k))) * 20.0).toInt
  }

  // ---------------------------------- RELEASED CODE, stage 1 ----------------------------------
  // obliv_agg_presort + obliv_agg_stage1, statement by statement:
  //   cnts[b] += 1 indexes the counter of the record's bucket directly; fillers get their buckets by
  //   the code's reverse loop (cur_bucket from n_out - 1 down). The code does not call build_buckets:
  //   it pads every bucket to padding_len and sorts, so the ODistribute slot stays 0.
  def codeStage1(keys: Array[Int], N: Int, pk: Packer, ph: Phases, seed: Long): Array[Array[Long]] = {
    val n = keys.length
    osortKeys(keys); ph.stop(A3_OSORT)                           // presort by (is_dummy, key, is_valid)
    val recs = countScan(keys); ph.stop(A3_SCAN)                 // stage-1 aggregation scan
    val paddingLen = calc(N, n)                                  // padding_len = calc(n_out, part.len())
    val total = paddingLen * N
    val rng = new java.util.SplittableRandom(seed)
    val data = new Array[Long](total)
    val cnts = new Array[Long](N)
    var i = 0
    while (i < n) {
      val r = recs(i)
      // b = if is_valid(d) { partitioner(key) } else { hash(rng.gen::<u64>()) % n_out }
      val b =
        if (recValid(r) == 1L) java.lang.Long.remainderUnsigned(mix64(recKey(r).toLong), N.toLong).toInt
        else java.lang.Long.remainderUnsigned(mix64(rng.nextLong()), N.toLong).toInt
      cnts(b) += 1                                               // cnts[b] += 1
      data(i) = pk.pkv(b.toLong, r)                              // set_field_partid(d, b)
      i += 1
    }
    ph.stop(A3_BUCKET)
    var j = 0
    while (j < N) { require(paddingLen >= cnts(j), "assert!(padding_len >= *cnt)"); cnts(j) = paddingLen - cnts(j); j += 1 }

    // Fillers: the key of the last record, default value, not valid. The code pops the last record,
    // resizes with fillers and pushes it back, so the fillers sit at [n - 1, total - 1) and the last
    // record at total - 1. n is public.
    if (n > 0 && total > n) {
      val last = data(n - 1)
      val filler = INVALID_BIT | (recs(n - 1) & (KEY_MASK << KEY_SHIFT))
      // The reverse loop: for d in data.iter_mut().rev(), fillers get cur_bucket, from n_out - 1 down.
      var curBucket = N - 1
      var idx = total - 2
      var stop = false
      while (idx >= n - 1 && !stop) {
        if (cnts(curBucket) == 0 && curBucket == 0) stop = true
        else {
          if (cnts(curBucket) == 0) curBucket -= 1
          data(idx) = pk.pkv(curBucket.toLong, filler)           // set_field_partid(d, cur_bucket)
          cnts(curBucket) -= 1
          idx -= 1
        }
      }
      data(total - 1) = last
    }
    ph.stop(A1_POS_PAD)

    OSort.sort(data); ph.stop(A1_OSORT)                          // sort by (is_dummy, partid, key, is_valid)
    Array.tabulate(N)(b => java.util.Arrays.copyOfRange(data, b * paddingLen, (b + 1) * paddingLen))   // chunks of padding_len
  }
}
