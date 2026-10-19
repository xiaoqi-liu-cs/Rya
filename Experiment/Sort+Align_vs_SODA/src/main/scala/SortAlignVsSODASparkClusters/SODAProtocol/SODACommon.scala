package SortAlignVsSODASparkClusters

// ============================================================================
// Record layout and the scans shared by both SODA versions. Copied from
// TEST_SODA/src/main/scala/TestSoda/Common.scala (verified there); only the
// parts SODA uses are kept.
//
// Keys are integers in [0, k), k = the number of distinct keys (Rya's input
// convention, Step0_Client_Data_Process).
// ============================================================================
object SODACommon {

  // --------------------------------------------------------------------------
  // Count record, one Long:  [invalid:1 @62 | key:31 @31 | count:31 @0]
  // Valid records come first when a record array is sorted as Longs, ordered
  // by key; invalid records follow. Requires key < 2^31 and count < 2^31.
  // EMPTY marks an unfilled output slot (the "bottom" of SODA's Alg. 2).
  // --------------------------------------------------------------------------
  val INVALID_BIT: Long = 1L << 62
  val KEY_SHIFT = 31
  val COUNT_MASK: Long = (1L << 31) - 1
  val KEY_MASK: Long = (1L << 31) - 1
  val EMPTY: Long = -1L
  // A dummy (padding) record of BuildBuckets (Alg. 1 line 10): invalid, and larger than every record,
  // so that it stays at the end of its bucket ("invalid records at end of each bucket") and every
  // bucket is one ascending run for the OMerge of stage 2 (flare pads with max_value likewise).
  val PAD_REC: Long = java.lang.Long.MAX_VALUE

  @inline def rec(key: Int, count: Int, valid: Boolean): Long =
    (if (valid) 0L else INVALID_BIT) | (key.toLong << KEY_SHIFT) | (count.toLong & COUNT_MASK)
  @inline def recKey(r: Long): Int = ((r >>> KEY_SHIFT) & KEY_MASK).toInt
  @inline def recCount(r: Long): Int = (r & COUNT_MASK).toInt
  // 1 iff r is a valid record (not invalid, not EMPTY).
  @inline def recValid(r: Long): Long = ((~r) >>> 62) & 1L

  // --------------------------------------------------------------------------
  // Step timer: named steps, accumulated nanoseconds.
  // --------------------------------------------------------------------------
  final class Phases(val names: Array[String]) {
    val nanos = new Array[Long](names.length)
    private var t0 = 0L
    def start(): Unit = { t0 = System.nanoTime() }
    def stop(idx: Int): Unit = { val t = System.nanoTime(); nanos(idx) += t - t0; t0 = t }
  }

  // --------------------------------------------------------------------------
  // OSort over the n keys (SODA's arbitrary-size bitonic sort, in place):
  // SODA Alg. 3 line 1, obliv_agg_presort.
  // --------------------------------------------------------------------------
  def osortKeys(keys: Array[Int]): Unit = OSort.sort(keys)

  // --------------------------------------------------------------------------
  // Aggregation scan over the sorted keys (SODA Alg. 3 line 2, the stage-1
  // scan of obliv_agg_stage1). The last pair of each run of equal keys becomes
  // a valid record carrying the run length; every other slot becomes an invalid
  // record with count 0. Branchless; the counter lives in a register.
  // --------------------------------------------------------------------------
  def countScan(sorted: Array[Int]): Array[Long] = {
    val n = sorted.length
    val out = new Array[Long](n)
    if (n == 0) return out
    var cnt = 1L
    var i = 0
    while (i < n - 1) {
      val cur = sorted(i)
      val diff = cur ^ sorted(i + 1)
      // lastMask = -1 iff the next key differs, i.e. i ends a run.
      val lastMask = ((diff | -diff) >> 31).toLong
      val base = cur.toLong << KEY_SHIFT
      out(i) = base | ((cnt & COUNT_MASK) & lastMask) | (INVALID_BIT & ~lastMask)
      cnt = (1L & lastMask) | ((cnt + 1L) & ~lastMask)
      i += 1
    }
    // The final element always ends its run (public index).
    out(n - 1) = (sorted(n - 1).toLong << KEY_SHIFT) | (cnt & COUNT_MASK)
    out
  }

  // --------------------------------------------------------------------------
  // Aggregation scan of stage 2 (Sec. 4.4: "further aggregated through a single
  // scan"; obliv_agg_stage2: one forward pass with merge_combiners that only
  // touches the previous and the current record). The valid records of a key are
  // adjacent after the OMerge (paper order (valid, key); released order
  // (key, valid)). When the previous and the current record are valid records of
  // the same key, the current one takes the sum and the previous one is marked
  // invalid, so the last valid record of every key holds its total.
  // Branchless; writes a(i - 1) and a(i) at every step.
  // --------------------------------------------------------------------------
  def mergeScan(a: Array[Long]): Unit = {
    val n = a.length
    if (n <= 1) return
    var prev = a(0)
    var i = 1
    while (i < n) {
      val cur = a(i)
      val bothValid = -(recValid(prev) & recValid(cur))       // -1 iff both are valid
      val d = (recKey(prev) ^ recKey(cur)).toLong
      val same = bothValid & ~((d | -d) >> 63)                // -1 iff valid and the same key
      val summed = (cur & ~COUNT_MASK) | ((recCount(cur).toLong + recCount(prev).toLong) & COUNT_MASK)
      val newCur = (summed & same) | (cur & ~same)            // cmov(same, cur.count, cur.count + prev.count)
      a(i - 1) = prev | (INVALID_BIT & same)                  // cmov(same, prev.valid, false)
      a(i) = newCur
      prev = newCur
      i += 1
    }
  }

  // The first `k` slots of a record array, as (key, count) for valid records
  // and (-1, -1) otherwise. Used only by the correctness checks.
  def compactedView(compacted: Array[Long], k: Int): Array[(Int, Int)] =
    Array.tabulate(k) { i =>
      if (i < compacted.length && recValid(compacted(i)) == 1L) (recKey(compacted(i)), recCount(compacted(i)))
      else (-1, -1)
    }

  // splitmix64 finalizer, used as SODA's Hash().
  @inline def mix64(x0: Long): Long = {
    var x = x0 + 0x9E3779B97F4A7C15L
    x = (x ^ (x >>> 30)) * 0xBF58476D1CE4E5B9L
    x = (x ^ (x >>> 27)) * 0x94D049BB133111EBL
    x ^ (x >>> 31)
  }
}
