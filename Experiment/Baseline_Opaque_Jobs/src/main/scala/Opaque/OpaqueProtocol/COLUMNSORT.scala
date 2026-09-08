package Opaque

import org.apache.spark.{Partitioner, SparkContext}
import org.apache.spark.rdd.RDD

/**
 * Implementation of Opaque's inter-machine oblivious sort.
 * STRICTLY FOLLOWS OPAQUE (NSDI'17) Sec. 5.1.2 and Figure 4: Leighton's column sort [20].
 *
 * Paper statement (Sec. 5.1.2):
 *   "given a sequence of B input items, we split these items into s partitions, where each
 *    partition has exactly r items (with padding if necessary). [...] We treat each partition
 *    as a column in column sort. The sorting algorithm has 8 steps: the odd-numbered steps are
 *    per-column sorts (implemented as intra-machine oblivious sorting), and the even-numbered
 *    steps shuffle the data deterministically. [...] The sorting algorithm has the restriction
 *    that r >= 2(s-1)^2."
 *
 * Correspondence table (Opaque Fig. 4  <->  code):
 *   Step 0  padding / layout             -> `layoutFor` + `pad`         (Sec. 5.1.2 "with padding if necessary")
 *   Step 1  sort each column             -> `sortColumns`
 *   Step 2  shuffle: transpose           -> `permute(transposeMap)`
 *   Step 3  sort each column             -> `sortColumns`
 *   Step 4  shuffle: untranspose         -> `permute(untransposeMap)`
 *   Step 5  sort each column             -> `sortColumns`
 *   Step 6  shuffle: shift down by r/2   -> `shiftDown`   (adds column s, -inf / +inf fillers)
 *   Step 7  sort each column             -> `sortColumns` (over s+1 columns)
 *   Step 8  shuffle: shift up by r/2     -> `shiftUp`     (drops the filler slots, back to s columns)
 *
 * Security property the paper relies on (Sec. 5.1.2):
 *   "as an oblivious operator, it preserves the balance of the partitions. This means that after
 *    a sort, a partition will have exactly the same number of items as before. Partition balance
 *    is required to avoid leaking any information regarding the underlying data's distribution."
 *   Every one of the 8 steps here moves exactly r items per column, and the destination of each
 *   item is a function of its CURRENT SLOT INDEX only - never of its key. There is no alpha, no
 *   histogram and no data-dependent padding anywhere in Opaque: all four network shuffles carry
 *   exactly r records between a fixed pair of workers regardless of the key distribution.
 *
 * Intra-machine sort (Sec. 5.1.1):
 *   "If the total size of the data to be sorted on a single machine fits inside the OM, then it
 *    is possible to load everything into the OM, sort using quicksort, then re-encrypt and write
 *    out the result."
 *   `sortColumns` therefore uses a plain primitive quicksort (java.util.Arrays.sort on long[],
 *   which is a dual-pivot quicksort). Memory obliviousness of that sort is delegated to the
 *   oblivious memory / EPC, exactly as Opaque assumes. This is the same assumption Weave makes
 *   for its own enclave-resident state, so the Opaque and Weave arms sit at the same security
 *   level and only the shuffle algorithm differs.
 *
 * Record encoding (matches the convention already used across this codebase):
 *   meta(i) = (key.toLong << 32) | slot,  slot in [0, r)
 *   - a real record    : key = the intermediate key
 *   - a padding dummy  : key = Int.MaxValue  (sorts to the global tail, dropped by the consumer)
 *   - a step-6 -inf filler : key = Int.MinValue
 *   - a step-6 +inf filler : key = Int.MaxValue
 *   Sorting meta as a signed long orders by key first and by slot second, so the sort is
 *   deterministic and the record array can be permuted by the recovered slot.
 */
/**
 * Exact-placement partitioner: the routing key IS the destination partition index.
 *
 * Declared at top level on purpose. A class nested inside a Scala object carries an $outer pointer
 * to that object, and Spark would then have to serialize the enclosing object when it ships the
 * partitioner, which fails because a plain Scala object is not Serializable.
 *
 * Spark's repartitionByRange cannot be used in its place: it chooses its boundaries by SAMPLING, so
 * it cannot realize a deterministic permutation, and column sort's correctness and its partition
 * balance both depend on every item landing in the exact column the index map names.
 */
private[Opaque] class ColumnPartitioner(val numCols: Int) extends Partitioner {
  override def numPartitions: Int = numCols
  override def getPartition(key: Any): Int = key.asInstanceOf[Int]
  override def equals(other: Any): Boolean = other match {
    case p: ColumnPartitioner => p.numCols == numCols
    case _ => false
  }
  override def hashCode(): Int = numCols
}

object COLUMNSORT {

  // Reserved key values. Int.MaxValue is the dummy tag used by the reducer jobs; Int.MinValue is
  // used only for the transient -inf fillers that steps 6-8 create and destroy.
  final val DUMMY_KEY: Int = Int.MaxValue
  final val NEG_INF_KEY: Int = Int.MinValue

  /** Public geometry of the column sort. s columns, r rows, s*r total slots. */
  case class Layout(s: Int, r: Int, nGlobalTotal: Int) {
    def totalSlots: Long = s.toLong * r.toLong
    def half: Int = r / 2
    /** Number of REAL records in column j. Deterministic and public: it depends only on N and r. */
    def realCountOf(j: Int): Int = {
      val remaining = nGlobalTotal.toLong - j.toLong * r.toLong
      if (remaining <= 0L) 0 else if (remaining >= r.toLong) r else remaining.toInt
    }
    def realCounts: Array[Int] = Array.tabulate(s)(realCountOf)
  }

  // ===============================================================================================
  // Step 0: choose the public layout (Sec. 5.1.2)
  // r must satisfy: r >= ceil(N/s) so every real record has a slot; s | r so the transpose of
  // step 2 reshapes cleanly; r even so the r/2 shift of step 6 is well defined; and Opaque's
  // stated restriction r >= 2(s-1)^2.
  // ===============================================================================================
  def layoutFor(nGlobalTotal: Int, s: Int): Layout = {
    require(s >= 1, s"column sort needs at least 1 partition, got $s")
    // r must be a multiple of s and even, so round up to a multiple of lcm(s, 2).
    val step = if (s % 2 == 0) s else 2 * s
    val rNeeded = math.ceil(nGlobalTotal.toDouble / s).toLong
    // Opaque Sec. 5.1.2: "The sorting algorithm has the restriction that r >= 2(s-1)^2".
    val rRestriction = 2L * (s - 1).toLong * (s - 1).toLong
    // max(1, ...) keeps the layout well formed for the degenerate N = 0 / s = 1 case.
    val rMin = math.max(1L, math.max(rNeeded, rRestriction))
    val r = (((rMin + step - 1) / step) * step).toInt
    require(r > 0 && r.toLong * s.toLong <= Int.MaxValue.toLong,
            s"column sort layout overflows: s=$s r=$r")

    if (rRestriction > rNeeded) {
      println(Console.YELLOW + f"      [COLUMNSORT] r inflated from $rNeeded to $r to satisfy Opaque's " +
              f"restriction r >= 2(s-1)^2 = $rRestriction. Padding ratio ${r.toLong * s / math.max(1, nGlobalTotal).toDouble}%.2fx." + Console.RESET)
    }
    Layout(s, r, nGlobalTotal)
  }

  // A single column held in one worker: parallel arrays of sort metadata and payloads.
  // `meta(i) = (key << 32) | slot` and `recs(slot)` is the payload for that slot.
  private type Column = (Array[Long], Array[Array[String]])

  // ===============================================================================================
  // Step 0 (padding): place the N real records into s columns of exactly r slots.
  // Opaque Sec. 5.1.2: "we split these items into s partitions, where each partition has exactly r
  // items (with padding if necessary)". The split is by global record index, so it is a public,
  // key-independent function; the number of padding dummies, s*r - N, is public too.
  // ===============================================================================================
  private def pad(
      recordsRDD: RDD[(Int, Array[String])],
      layout: Layout,
      numFields: Int,
      nanos: org.apache.spark.util.LongAccumulator
  ): RDD[(Int, Column)] = {
    val Layout(s, r, _) = layout

    // Global index g -> column g/r, row g%r. zipWithIndex is a deterministic scan, not a shuffle.
    val routed = recordsRDD.zipWithIndex().map { case ((key, rec), g) =>
      ((g / r).toInt, (((g % r).toInt), key, rec))
    }.partitionBy(new ColumnPartitioner(s))

    routed.mapPartitionsWithIndex({ (col, iter) =>
      val t0 = System.nanoTime()
      // Every column materializes exactly r slots, whether or not real records fill them, so the
      // allocation trace is identical across columns and across datasets.
      val meta = new Array[Long](r)
      val recs = new Array[Array[String]](r)
      val dummyRec = Array.fill(numFields)("DUMMY")
      var i = 0
      while (i < r) {
        meta(i) = (DUMMY_KEY.toLong << 32) | i.toLong
        recs(i) = dummyRec
        i += 1
      }
      while (iter.hasNext) {
        val (row, key, rec) = iter.next()._2
        meta(row) = (key.toLong << 32) | row.toLong
        recs(row) = rec
      }
      nanos.add(System.nanoTime() - t0)
      Iterator((col, (meta, recs)))
    }, preservesPartitioning = true)
  }

  // ===============================================================================================
  // Odd steps 1, 3, 5, 7: per-column sort (Opaque Sec. 5.1.1, quicksort inside the OM).
  // Sorting the packed longs orders by key and then by slot; the payloads are then permuted into
  // the new slot order so that `recs(i)` again matches `meta(i)`.
  // ===============================================================================================
  private def sortColumns(rdd: RDD[(Int, Column)], nanos: org.apache.spark.util.LongAccumulator): RDD[(Int, Column)] =
    rdd.mapValues { case (meta, recs) =>
      val t0 = System.nanoTime()
      // Opaque Sec. 5.1.1. INTRASORT selects between the fast path (the column fits in the OM, one
      // quicksort) and the general path (the column is cut into OM-sized blocks, each quicksorted,
      // then a bitonic network over the blocks). It sorts meta and permutes recs to match.
      INTRASORT.sort(meta, recs)
      // Rewrite the slot field so that each item's slot is again its position in this column.
      val n = meta.length
      var i = 0
      while (i < n) {
        meta(i) = (meta(i) & 0xFFFFFFFF00000000L) | i.toLong
        i += 1
      }
      nanos.add(System.nanoTime() - t0)
      (meta, recs)
    }

  // ===============================================================================================
  // Even steps 2, 4: deterministic shuffle driven by a pure index map.
  // `dest(p)` maps a column-major global position p = col*r + row to its new global position.
  // The map never reads a key, so the traffic matrix is fixed: every column sends exactly r/s
  // records to every other column.
  // ===============================================================================================
  private def permute(
      rdd: RDD[(Int, Column)],
      layout: Layout,
      numCols: Int,
      dest: Long => Long,
      nanos: org.apache.spark.util.LongAccumulator
  ): RDD[(Int, Column)] = {
    val r = layout.r
    val routed = rdd.flatMap { case (col, (meta, recs)) =>
      val t0 = System.nanoTime()
      val out = new Array[(Int, (Int, Long, Array[String]))](meta.length)
      var i = 0
      while (i < meta.length) {
        val q = dest(col.toLong * r.toLong + i.toLong)
        val destCol = (q / r).toInt
        val destRow = (q % r).toInt
        // Carry the key only; the destination rewrites the slot field itself.
        out(i) = (destCol, (destRow, meta(i) & 0xFFFFFFFF00000000L, recs(i)))
        i += 1
      }
      nanos.add(System.nanoTime() - t0)
      out.iterator
    }.partitionBy(new ColumnPartitioner(numCols))

    routed.mapPartitionsWithIndex({ (col, iter) =>
      val t0 = System.nanoTime()
      val meta = new Array[Long](r)
      val recs = new Array[Array[String]](r)
      while (iter.hasNext) {
        val (row, keyBits, rec) = iter.next()._2
        meta(row) = keyBits | row.toLong
        recs(row) = rec
      }
      nanos.add(System.nanoTime() - t0)
      Iterator((col, (meta, recs)))
    }, preservesPartitioning = true)
  }

  // ===============================================================================================
  // Run the 8 steps (Opaque Fig. 4).
  // ===============================================================================================
  def run(
      recordsRDD: RDD[(Int, Array[String])],
      layout: Layout,
      numFields: Int,
      sortNanos: org.apache.spark.util.LongAccumulator,
      shuffleNanos: org.apache.spark.util.LongAccumulator
  )(implicit sc: SparkContext): RDD[(Int, (Int, Array[String]))] = {

    val Layout(s, r, _) = layout

    // ---- Step 0: pad the input to s columns of exactly r slots -----------------------------------
    var cols = pad(recordsRDD, layout, numFields, shuffleNanos)

    // ---- Step 1 [sort]: sort each column ---------------------------------------------------------
    cols = sortColumns(cols, sortNanos)

    // ---- Step 2 [shuffle]: transpose --------------------------------------------------------------
    // Read the r x s matrix column by column and write it back row by row: the item at column-major
    // position p lands at (row p/s, col p%s), i.e. column-major position (p%s)*r + p/s.
    cols = permute(cols, layout, s, p => (p % s) * r.toLong + (p / s), shuffleNanos)

    // ---- Step 3 [sort] ---------------------------------------------------------------------------
    cols = sortColumns(cols, sortNanos)

    // ---- Step 4 [shuffle]: untranspose (inverse of step 2) ---------------------------------------
    // The item at (row i, col j) is the q-th in row-major order, q = i*s + j, and returns to
    // column-major position q, i.e. (row q%r, col q/r).
    cols = permute(cols, layout, s, p => ((p % r) * s.toLong + (p / r)), shuffleNanos)

    // ---- Step 5 [sort] ---------------------------------------------------------------------------
    cols = sortColumns(cols, sortNanos)

    // ---- Step 6 [shuffle]: shift down by r/2 -----------------------------------------------------
    // Leighton's shift introduces one extra column s. Every item moves down by h = r/2 slots, the
    // h vacated slots at the top of column 0 are filled with -inf and the h trailing slots of the
    // new column s are filled with +inf. All s+1 columns hold exactly r items.
    cols = shiftDown(cols, layout, numFields, shuffleNanos)

    // ---- Step 7 [sort]: sort each of the s+1 columns ---------------------------------------------
    cols = sortColumns(cols, sortNanos)

    // ---- Step 8 [shuffle]: shift up by r/2 -------------------------------------------------------
    // The inverse shift. The h items that would move before slot 0 are exactly the -inf fillers and
    // the h items that would move past slot n-1 are exactly the +inf fillers, so both filler blocks
    // are dropped by position and the result is s columns of exactly r items, globally sorted in
    // column-major order.
    shiftUp(cols, layout, shuffleNanos)
  }

  // ===============================================================================================
  // Step 6: shift down by r/2 into s+1 columns.
  // ===============================================================================================
  private def shiftDown(
      rdd: RDD[(Int, Column)],
      layout: Layout,
      numFields: Int,
      nanos: org.apache.spark.util.LongAccumulator
  ): RDD[(Int, Column)] = {
    val Layout(s, r, _) = layout
    val h = layout.half

    val routed = rdd.flatMap { case (col, (meta, recs)) =>
      val t0 = System.nanoTime()
      val out = new Array[(Int, (Int, Long, Array[String]))](meta.length)
      var i = 0
      while (i < meta.length) {
        // No wrap-around: with the extra column s there are (s+1)*r slots and p + h always fits.
        val q = col.toLong * r.toLong + i.toLong + h.toLong
        out(i) = ((q / r).toInt, ((q % r).toInt, meta(i) & 0xFFFFFFFF00000000L, recs(i)))
        i += 1
      }
      nanos.add(System.nanoTime() - t0)
      out.iterator
    }.partitionBy(new ColumnPartitioner(s + 1))

    routed.mapPartitionsWithIndex({ (col, iter) =>
      val t0 = System.nanoTime()
      val meta = new Array[Long](r)
      val recs = new Array[Array[String]](r)
      val fillerRec = Array.fill(numFields)("DUMMY")
      // Pre-fill the two filler blocks. Both are at fixed, public positions.
      var i = 0
      while (i < r) {
        // Top h slots of column 0 become -inf; bottom h slots of column s become +inf.
        val isNegInf = (col == 0) && (i < h)
        val isPosInf = (col == s) && (i >= h)
        if (isNegInf) meta(i) = (NEG_INF_KEY.toLong << 32) | i.toLong
        else if (isPosInf) meta(i) = (DUMMY_KEY.toLong << 32) | i.toLong
        if (isNegInf || isPosInf) recs(i) = fillerRec
        i += 1
      }
      while (iter.hasNext) {
        val (row, keyBits, rec) = iter.next()._2
        meta(row) = keyBits | row.toLong
        recs(row) = rec
      }
      nanos.add(System.nanoTime() - t0)
      Iterator((col, (meta, recs)))
    }, preservesPartitioning = true)
  }

  // ===============================================================================================
  // Step 8: shift up by r/2, back to s columns, emitting (reducerId, (key, record)).
  // ===============================================================================================
  private def shiftUp(
      rdd: RDD[(Int, Column)],
      layout: Layout,
      nanos: org.apache.spark.util.LongAccumulator
  ): RDD[(Int, (Int, Array[String]))] = {
    val Layout(s, r, _) = layout
    val h = layout.half
    val n = layout.totalSlots

    val routed = rdd.flatMap { case (col, (meta, recs)) =>
      val t0 = System.nanoTime()
      val out = scala.collection.mutable.ArrayBuilder.make[(Int, (Int, Int, Array[String]))]()
      var i = 0
      while (i < meta.length) {
        val q = col.toLong * r.toLong + i.toLong - h.toLong
        // q < 0 drops the -inf block, q >= n drops the +inf block. Both are filler-only by
        // construction and both have exactly h members, so (s+1)*r - 2h = s*r items survive.
        // The two dropped blocks sit at fixed public positions, so this is not a data-dependent
        // filter: every column emits either r, r-h or r items by a rule that only reads `col`.
        if (q >= 0L && q < n) {
          out += (((q / r).toInt, ((q % r).toInt, (meta(i) >> 32).toInt, recs(i))))
        }
        i += 1
      }
      nanos.add(System.nanoTime() - t0)
      out.result().iterator
    }.partitionBy(new ColumnPartitioner(s))

    // Re-establish the within-column order. Spark's shuffle does not preserve order, but the
    // destination slot of every item is already known, so an O(r) scatter restores the exact
    // column-major order of Leighton's step 8 without a fifth sort.
    routed.mapPartitionsWithIndex({ (reducerId, iter) =>
      val t0 = System.nanoTime()
      val slot = new Array[(Int, Array[String])](r)
      while (iter.hasNext) {
        val (row, key, rec) = iter.next()._2
        slot(row) = (key, rec)
      }
      nanos.add(System.nanoTime() - t0)
      slot.iterator.map(kv => (reducerId, kv))
    }, preservesPartitioning = true)
  }
}
