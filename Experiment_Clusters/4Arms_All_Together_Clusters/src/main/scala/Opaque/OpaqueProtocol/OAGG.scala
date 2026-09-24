package Opaque

import org.apache.spark.rdd.RDD

/**
 * Implementation of Opaque's distributed oblivious aggregation (group-by).
 * STRICTLY FOLLOWS OPAQUE (NSDI'17) Sec. 5.2.2 "High-cardinality aggregation" and Figure 5.
 *
 * Why this operator is needed at all: unlike Weave and Rya, Opaque has no histogram phase, so the
 * HistogramCount job cannot be answered for free. And unlike Rya's OALLOC, column sort explicitly
 * does NOT co-locate a group on one machine - Opaque Sec. 5.1.2:
 *   "balanced partitioning is incompatible with co-locating all records of a given group. Instead,
 *    records with identical grouping attributes may be split across partitions. Operators that
 *    consume the output of column sort must therefore be able to transfer information between
 *    adjacent partitions obliviously and efficiently."
 * Stages 2-4 below are exactly that boundary-processing machinery.
 *
 * Correspondence table (Opaque Sec. 5.2.2  <->  code):
 *   Stage 1 [sort]              "Obliviously sort all records based on the grouping attributes."
 *                               -> supplied by COLUMNSORT, which is this baseline's shuffle. Not
 *                                  repeated here.
 *   Stage 2 [per-partition scan 1]
 *                               "Each worker scans its partition once to gather some statistics,
 *                                which include the partition's first and last rows, as well as
 *                                partial aggregates of the last group in this partition."
 *                               -> `stage2`
 *   Stage 3 [boundary processing]
 *                               "All of the statistics from stage 2 are collected into a single
 *                                partition. The worker assigned this partition will scan all of the
 *                                statistics and compute one global partial aggregate (GPA) per
 *                                partition. Each partition's GPA should be given to the next
 *                                partition. The first partition always receives a dummy GPA."
 *                               -> `stage3`
 *   Stage 4 [per-partition scan 2]
 *                               "Each partition receives a GPA, which will be used to produce the
 *                                final aggregation results. [...] one record needs to be output for
 *                                every input record, and output rows are marked as dummy if
 *                                necessary (e.g., returning -1 for the count result)."
 *                               -> `stage4`
 *   Stage 5 [sort and filter]   "Obliviously sort the dummy records after the real records, and
 *                                filter out the dummies."
 *                               -> `stage5`, see DEVIATION D3 in ALGORITHM_MAP.md: the sort is kept
 *                                  but the filter is not applied, which is Opaque's own
 *                                  "oblivious pad mode" behaviour (Sec. 5.3, "never reduce the
 *                                  output size of a relational operator until the end of the
 *                                  query"). It is also what every other arm of this experiment does,
 *                                  so the output volume stays data-independent.
 *
 * Aggregation function: COUNT, which is what the HistogramCount workload needs.
 *
 * Record layout on the wire, matching the rest of this codebase:
 *   (key, Array(keyString, countString)). A dummy output row carries key = Int.MaxValue and
 *   count = "-1", exactly the marker the paper names.
 */
/**
 * The per-partition statistics of Stage 2 (Opaque Fig. 5: first row, last row, partial aggregate R_i).
 *
 * Declared at top level, not nested inside object OAGG: a class nested in a Scala object carries an
 * $outer pointer to that object, and these values are broadcast to every executor.
 */
case class Boundary(
    partIdx: Int,
    firstKey: Int,   // grouping attribute of the partition's first row
    lastKey: Int,    // grouping attribute of the partition's last row
    lastCount: Int,  // partial aggregate of the LAST group in this partition
    isEmpty: Boolean // a partition holding no real record at all
)

/** The Stage 3 output handed to a partition: the global partial aggregate of its predecessor. */
case class GPA(key: Int, count: Int, isDummy: Boolean)

object OAGG {

  final val DUMMY_KEY: Int = Int.MaxValue

  // ===============================================================================================
  // Stage 2 [per-partition scan 1]
  // One linear scan over the whole partition. Every partition returns exactly one Boundary, so the
  // volume leaving each worker is a single fixed-size record no matter how many groups it holds.
  //
  // Note on the coding style in this file: unlike Rya's reducer jobs, the Opaque operators are
  // written as ordinary straight-line code rather than branchless code. That is faithful to Opaque,
  // which delegates intra-machine access-pattern hiding to the oblivious memory (Sec. 3.2 and
  // Sec. 5.1.1) instead of to the algorithm - the same assumption the local quicksorts inside
  // COLUMNSORT rely on. The scan itself is data-independent: it touches every row exactly once.
  // ===============================================================================================
  def stage2(sortedRDD: RDD[(Int, Array[Byte])], metrics: OpaqueMetrics): Array[Boundary] = {
    sortedRDD.mapPartitionsWithIndex { (partIdx, iter) =>
      // Timed inside the task like every other reducer job. The read loop is charged to shuffle-in;
      // it also carries the scan, as the read loop of Weave's and NativeSpark's histogram does.
      val start = System.nanoTime()
      var firstKey = DUMMY_KEY
      var lastKey = DUMMY_KEY
      var lastCount = 0
      var seenReal = false

      // Timing boundary: TimedIO.pull charges the pull only; the loop below counts as phase CPU.
      val iterTimed = TimedIO.pull(iter, metrics.reducerInAcc, null)
      while (iterTimed.hasNext) {
        val key = iterTimed.next()._1
        if (key != DUMMY_KEY) {
          if (!seenReal) {
            // "the partition's first row"
            firstKey = key
            seenReal = true
            lastKey = key
            lastCount = 1
          } else if (key == lastKey) {
            // "partial aggregates of the last group in this partition"
            lastCount += 1
          } else {
            lastKey = key
            lastCount = 1
          }
        }
      }

      metrics.reducerJobTimeAcc.add(System.nanoTime() - start)
      Iterator(Boundary(partIdx, firstKey, lastKey, lastCount, !seenReal))
    }.collect().sortBy(_.partIdx)
  }

  // ===============================================================================================
  // Stage 3 [boundary processing]
  // Runs on ONE worker over s fixed-size statistics records (Opaque Fig. 5). It produces one GPA
  // per partition; partition i is handed the accumulated count of the group that spans the boundary
  // between partition i-1 and partition i.
  // ===============================================================================================
  def stage3(boundaries: Array[Boundary]): Array[GPA] = {
    val s = boundaries.length
    val gpa = new Array[GPA](s)

    // "The first partition always receives a dummy GPA since it is not preceded by any other
    // partition."
    if (s > 0) gpa(0) = GPA(DUMMY_KEY, 0, isDummy = true)

    var carryKey = DUMMY_KEY
    var carryCount = 0
    var i = 0
    while (i < s - 1) {
      val b = boundaries(i)
      if (b.isEmpty) {
        // An empty partition passes its predecessor's carry through untouched.
      } else if (b.lastKey == carryKey) {
        // The trailing group of partition i is the same group that was already open.
        carryCount += b.lastCount
      } else {
        carryKey = b.lastKey
        carryCount = b.lastCount
      }
      // Partition i+1 receives the running total of the group that is still open at the boundary.
      gpa(i + 1) = if (carryKey == DUMMY_KEY) GPA(DUMMY_KEY, 0, isDummy = true)
                   else GPA(carryKey, carryCount, isDummy = false)
      i += 1
    }
    gpa
  }

  // ===============================================================================================
  // Stage 4 [per-partition scan 2] + Stage 5 [sort]
  // One linear scan producing exactly one output row per input row, then a local sort that sinks
  // the dummy rows to the tail of the partition.
  //
  // The rule for emitting a real result: a group's total is emitted at the LAST row of that group,
  // and only if this partition owns that last row (i.e. the group does not continue into the next
  // partition). A group that starts in an earlier partition picks up its prefix from the GPA.
  // ===============================================================================================
  def stage4and5(
      sortedRDD: RDD[(Int, Array[Byte])],
      gpaBroadcast: org.apache.spark.broadcast.Broadcast[Array[GPA]],
      boundariesBroadcast: org.apache.spark.broadcast.Broadcast[Array[Boundary]],
      metrics: OpaqueMetrics
  ): RDD[(Int, Array[String])] = {

    sortedRDD.mapPartitionsWithIndex { (partIdx, iter) =>
      val start = System.nanoTime()
      val gpaArr = gpaBroadcast.value
      val bounds = boundariesBroadcast.value
      val s = bounds.length

      // The first REAL key of the next non-empty partition. If this partition's trailing group
      // continues there, the total must not be emitted here.
      var nextFirstKey = DUMMY_KEY
      var j = partIdx + 1
      while (j < s) {
        if (!bounds(j).isEmpty && nextFirstKey == DUMMY_KEY) nextFirstKey = bounds(j).firstKey
        j += 1
      }

      val myGpa = if (partIdx < gpaArr.length && gpaArr(partIdx) != null) gpaArr(partIdx)
                  else GPA(DUMMY_KEY, 0, isDummy = true)

      // Stage 4: single scan, one output row per input row.
      val out = scala.collection.mutable.ArrayBuilder.make[(Int, Array[String])]()
      var curKey = DUMMY_KEY
      var curCount = 0
      var started = false
      var pending: (Int, Int) = null // (key, total) waiting to be emitted at the group's last row

      // Stage 4's scan is the read loop, so it is charged to shuffle-in (see stage2).
      // Timing boundary: TimedIO.pull charges the pull only; the loop below counts as phase CPU.
      val iterTimed = TimedIO.pull(iter, metrics.reducerInAcc, null)
      while (iterTimed.hasNext) {
        val key = iterTimed.next()._1
        val isReal = key != DUMMY_KEY

        if (isReal && !started) {
          started = true
          curKey = key
          // A group that spans the boundary inherits its prefix from the GPA of Stage 3.
          curCount = if (!myGpa.isDummy && myGpa.key == key) myGpa.count + 1 else 1
        } else if (isReal && key == curKey) {
          curCount += 1
        } else if (isReal) {
          // The previous group is complete inside this partition: it becomes the emitted result.
          pending = (curKey, curCount)
          curKey = key
          curCount = 1
        }

        // Exactly one row is produced per input row; it is real only when a group just closed.
        if (pending != null) {
          out += ((pending._1, Array(pending._1.toString, pending._2.toString)))
          pending = null
        } else {
          // "output rows are marked as dummy if necessary (e.g., returning -1 for the count result)"
          out += ((DUMMY_KEY, Array("DUMMY", "-1")))
        }
      }

      var result = out.result()

      // The trailing group of this partition is emitted here only if it does not continue into the
      // next partition; otherwise the later partition owns it.
      if (started && curKey != nextFirstKey) {
        var placed = false
        var i = 0
        while (i < result.length && !placed) {
          if (result(i)._1 == DUMMY_KEY) {
            result(i) = (curKey, Array(curKey.toString, curCount.toString))
            placed = true
          }
          i += 1
        }
      }

      // Stage 5 [sort]: order by key, which restores the ascending group order and sinks every
      // dummy row (key = Int.MaxValue) to the tail of the partition. The partition still returns
      // exactly as many rows as it received, so the output volume stays data-independent.
      // [OPAQUE] Stage 5 [sort]: "Obliviously sort the dummy records after the real records."
      // The paper says OBLIVIOUSLY, so this has to be the same oblivious sort the rest of Opaque
      // uses and must honour OPAQUE_LOCAL_SORT. It used to be java.util.Arrays.sort with a
      // comparator, which is an ordinary comparison sort: data-dependent branches, data-dependent
      // access, and no relation to the oblivious memory model at all.
      //
      // meta = (key << 32) | slot is COLUMNSORT's own encoding, so the default slot mask applies.
      // Keys may be negative, so the OsortWhole branch keeps its key re-derivation: leave
      // packedNonNegative at its default.
      val n5 = result.length
      val meta5 = new Array[Long](n5)
      val recs5 = new Array[Array[String]](n5)
      var j5 = 0
      while (j5 < n5) {
        meta5(j5) = (result(j5)._1.toLong << 32) | j5.toLong
        recs5(j5) = result(j5)._2
        j5 += 1
      }
      INTRASORT.sort(meta5, recs5)
      // Rebuilding the output tuples the caller consumes is charged to build-out, as in the other arms.
      val tOut = System.nanoTime()
      j5 = 0
      while (j5 < n5) {
        result(j5) = ((meta5(j5) >> 32).toInt, recs5(j5))
        j5 += 1
      }
      metrics.reducerOutAcc.add(System.nanoTime() - tOut)

      metrics.reducerJobTimeAcc.add(System.nanoTime() - start)
      result.iterator
    }
  }
}
