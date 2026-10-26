package Rya

// Spark dependencies
import org.apache.spark.rdd.RDD
import org.apache.spark.SparkContext

// =================================================================================================
// Job "samplinghistogram" (2026-10-26): the exact histogram when the number of keys k is NOT public, so no
// k-slot (k = n) histogram is built anywhere.
//
//   map      every record becomes (key, 1): the payload shipped is the 1-field record "1" (RyaJobs), the
//            map function of HistogramCount, so the shuffle carries no record payload.
//   protocol SAMPLING=true (forced for this job): the sampled histogram only places the reducer
//            boundaries; OALLOCSampling sends every weaver -> reducer pair exactly its quota, so every
//            reducer receives exactly n_r pairs, its real (key, 1) pairs and dummies.
//   reducer  this object, the exact counts of the keys it owns, doubly oblivious:
//            1. pack (key, isDummy) of every slot and OSORT    -> equal keys contiguous, dummies last
//            2. scan: the last slot of every run of a real key carries (key, run length)
//            3. OCompact the marked slots to the front        -> (key, count) rows in key order
//            4. emit exactly n_r rows (the public reducer input size), dummies after the real rows
// The reducers own disjoint key ranges (globalsort's order), so every key is counted on one reducer and
// the union of the reducers' rows is the exact histogram. Nothing here depends on k.
// =================================================================================================
object SamplingHistogramJob {

  private final val EMIT_CHUNK = 65536

  def run(shuffledRDD: RDD[(Int, Array[Byte])], metrics: RyaMetrics)(implicit sc: SparkContext): RDD[(Int, Array[String])] = {
    shuffledRDD.mapPartitions { iter =>
      val start = System.nanoTime()

      // --- 1. pack (key, isDummy) for every slot, real or dummy, and OSORT ---------------------------
      val metaB = scala.collection.mutable.ArrayBuilder.make[Long]()
      // Timing boundary: TimedIO.pull charges the pull only; the loop below counts as phase CPU.
      val iterTimed = TimedIO.pull(iter, metrics.reducerInAcc, null)
      while (iterTimed.hasNext) {
        val key = iterTimed.next()._1
        val diff = key ^ Int.MaxValue
        val isDummy = 1L - (((diff | -diff) >>> 31) & 1L)
        metaB += ((key.toLong << 32) | (isDummy << 31))
      }
      val meta = metaB.result()
      metaB.clear()
      val n = meta.length

      if (n == 0) {
        metrics.reducerJobTimeAcc.add(System.nanoTime() - start)
        Iterator.empty
      } else {
        OSORT_KeyCounterPair.runOSORT(meta)

        // --- 2. scan: run lengths; the last slot of a real run carries (key, count) --------------------
        // (key, isDummy) = meta >>> 31. Packed result: key in the high 32 bits, count in the low 32 bits.
        val packed = new Array[Long](n)
        val marks = new Array[Int](n)
        var run = 0L
        var i = 0
        while (i < n) {
          val group = meta(i) >>> 31
          run += 1L
          // lastMask = -1 iff slot i ends its run; i == n - 1 is a PUBLIC index, so it is peeled.
          val lastMask: Long = if (i == n - 1) -1L else { val d = group ^ (meta(i + 1) >>> 31); (d | -d) >> 63 }
          val realMask: Long = (meta(i) >>> 31 & 1L) - 1L          // -1 iff isDummy == 0
          val mark = lastMask & realMask
          packed(i) = (meta(i) & 0xFFFFFFFF00000000L) | (run & mark & 0xFFFFFFFFL)
          marks(i) = (mark & 1L).toInt
          run = run & ~lastMask                                     // a new run starts after a run end
          i += 1
        }

        // --- 3. oblivious compaction: the (key, count) rows move to the front, in key order ----------
        OCompact.run(packed, marks, n)
        metrics.reducerJobTimeAcc.add(System.nanoTime() - start)

        // --- 4. emit exactly n rows: marks(i) = 1 for the first (number of real rows) slots ---------
        val dummyRow = Array("DUMMY", "DUMMY")
        (0 until n by EMIT_CHUNK).iterator.flatMap { off =>
          val t = System.nanoTime()
          val len = math.min(EMIT_CHUNK, n - off)
          val buf = new Array[(Int, Array[String])](len)
          var j = 0
          while (j < len) {
            val p = packed(off + j)
            val k = (p >>> 32).toInt
            buf(j) = if (marks(off + j) == 1) (k, Array(k.toString, (p & 0xFFFFFFFFL).toString)) else (Int.MaxValue, dummyRow)
            j += 1
          }
          val d = System.nanoTime() - t
          metrics.reducerOutAcc.add(d)
          metrics.reducerJobTimeAcc.add(d)
          buf.iterator
        }
      }
    }
  }
}
