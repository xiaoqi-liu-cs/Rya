package Opaque

/**
 * Opaque's inter-machine oblivious sort, WITH FULL STEP-BY-STEP VISUALIZATION.
 * STRICTLY FOLLOWS OPAQUE (NSDI'17) Sec. 5.1.2 and Figure 4: Leighton's column sort.
 *
 * This is the teaching version of
 *   Experiment/Baseline_Opaque_Jobs/src/main/scala/Opaque/OpaqueProtocol/COLUMNSORT.scala
 *
 * The ONLY difference is the plumbing. There, the s columns live in s Spark partitions and each
 * even step is a network shuffle; here they are s arrays in one JVM and each even step is a loop.
 * The index arithmetic - which IS the algorithm - is copied verbatim, so every number printed below
 * is the number the distributed baseline computes:
 *
 *   step 2  transpose      q = (p % s) * r + p / s
 *   step 4  untranspose    q = (p % r) * s + p / r
 *   step 6  shift down     q = (p + r/2) mod s*r          (wrap-around, stays in s columns)
 *   step 8  shift up       q = (p' - r/2) mod s*r         (p' first swaps the two halves of column 0)
 *
 * where p and q are COLUMN-MAJOR global positions, p = col * r + row.
 *
 * D1/D2 (synced from the Jobs version): steps 6-8 use Fig. 4's s-column cyclic form, and step 8 is a
 * deterministic placement with no fifth sort. The earlier s+1-column form with -inf / +inf fillers is
 * kept below as shiftDown / shiftUp, but run() no longer calls it.
 *
 * Paper statement (Sec. 5.1.2):
 *   "given a sequence of B input items, we split these items into s partitions, where each
 *    partition has exactly r items (with padding if necessary). [...] The sorting algorithm has
 *    8 steps: the odd-numbered steps are per-column sorts (implemented as intra-machine oblivious
 *    sorting), and the even-numbered steps shuffle the data deterministically. [...] The sorting
 *    algorithm has the restriction that r >= 2(s-1)^2."
 *
 * Record encoding: meta = (key.toLong << 32) | slot, slot in [0, r).
 */
object COLUMNSORT {

  final val DUMMY_KEY: Int = Int.MaxValue    // padding, and the step-6 +infinity filler
  final val NEG_INF_KEY: Int = Int.MinValue  // the step-6 -infinity filler

  case class Layout(s: Int, r: Int, nGlobalTotal: Int) {
    def totalSlots: Int = s * r
    def half: Int = r / 2
    /** Real records in column j. Public: it depends only on N and r, never on the keys. */
    def realCountOf(j: Int): Int = {
      val remaining = nGlobalTotal - j * r
      if (remaining <= 0) 0 else if (remaining >= r) r else remaining
    }
  }

  // ===============================================================================================
  // Step 0a: choose the public layout (Sec. 5.1.2)
  // ===============================================================================================
  def layoutFor(nGlobalTotal: Int, s: Int): Layout = {
    require(s >= 1, s"column sort needs at least 1 partition, got $s")
    // r must be a multiple of s (the transpose reshapes cleanly) and even (the r/2 shift), so round
    // up to a multiple of lcm(s, 2).
    val step = if (s % 2 == 0) s else 2 * s
    val rNeeded = math.ceil(nGlobalTotal.toDouble / s).toLong
    val rRestriction = 2L * (s - 1).toLong * (s - 1).toLong
    val rMin = math.max(1L, math.max(rNeeded, rRestriction))
    val r = (((rMin + step - 1) / step) * step).toInt
    Layout(s, r, nGlobalTotal)
  }

  // A column: packed sort metadata plus the payloads, kept in step.
  type Column = (Array[Long], Array[Array[String]])

  // ===============================================================================================
  // Step 0b: pad the N records into s columns of exactly r slots.
  // ===============================================================================================
  def pad(keys: Array[Int], recs: Array[Array[String]], layout: Layout, numFields: Int): Array[Column] = {
    val Layout(s, r, n) = layout
    val cols = Array.tabulate(s) { _ =>
      val meta = new Array[Long](r)
      val pay = new Array[Array[String]](r)
      var i = 0
      while (i < r) { meta(i) = (DUMMY_KEY.toLong << 32) | i.toLong; pay(i) = Array.fill(numFields)("DUMMY"); i += 1 }
      (meta, pay)
    }
    // Global record index g -> column g/r, row g%r. A public, key-independent split.
    var g = 0
    while (g < n) {
      val c = g / r
      val row = g % r
      cols(c)._1(row) = (keys(g).toLong << 32) | row.toLong
      cols(c)._2(row) = recs(g)
      g += 1
    }
    cols
  }

  private def metaOnly(cols: Array[Column]): Array[Array[Long]] = cols.map(_._1)

  // ===============================================================================================
  // Odd steps 1, 3, 5, 7: sort each column with Opaque's intra-machine sort (Sec. 5.1.1).
  // ===============================================================================================
  private def sortColumns(cols: Array[Column], stepNo: Int, verboseSort: Boolean): Unit = {
    Viz.sub(s"STEP $stepNo [sort]  -  sort every column independently (Sec. 5.1.1)")
    println(s"    branch: ${INTRASORT.describe(cols(0)._1.length)}")
    for (j <- cols.indices) {
      val (meta, pay) = cols(j)
      // The inside of the sort is only unrolled for column 0; the other columns run the identical
      // fixed schedule, so printing them again would add noise, not information.
      if (verboseSort && j == 0)
        println(Console.BLUE + s"\n    == inside the sort of column 0 (columns 1..${cols.length - 1} run the identical schedule) ==" + Console.RESET)
      INTRASORT.sort(meta, pay, verboseSort && j == 0)
      // Restamp the slot field: each item's slot is again its position in this column.
      var i = 0
      while (i < meta.length) { meta(i) = (meta(i) & 0xFFFFFFFF00000000L) | i.toLong; i += 1 }
    }
    Viz.matrix(metaOnly(cols), s"after STEP $stepNo (each column now sorted top to bottom)")
  }

  // ===============================================================================================
  // Even steps 2, 4, 6, 8: deterministic shuffle driven by a pure index map.
  // `explain` lines are printed under the index map; `afterLabel` overrides the matrix caption.
  // ===============================================================================================
  private def permute(cols: Array[Column], layout: Layout, stepNo: Int, name: String,
                      formula: String, dest: Int => Int,
                      explain: Seq[String] = Nil, afterLabel: String = ""): Array[Column] = {
    val Layout(s, r, _) = layout
    Viz.sub(s"STEP $stepNo [shuffle]  -  $name")
    println(s"    index map: $formula      (p = col*r + row, column-major)")
    explain.foreach(line => println(s"    $line"))

    val out = Array.tabulate(s)(_ => (new Array[Long](r), new Array[Array[String]](r)))
    val moves = scala.collection.mutable.ArrayBuilder.make[(Int, Int)]()
    val detail = scala.collection.mutable.ArrayBuilder.make[(Int, Int, Int, Int, Long)]()
    for (j <- 0 until s; i <- 0 until r) {
      val p = j * r + i
      val q = dest(p)
      val dc = q / r
      val dr = q % r
      out(dc)._1(dr) = (cols(j)._1(i) & 0xFFFFFFFF00000000L) | dr.toLong
      out(dc)._2(dr) = cols(j)._2(i)
      moves += ((j, dc))
      detail += ((j, i, dc, dr, cols(j)._1(i)))
    }
    Viz.sampleMoves(detail.result(), "individual moves:")
    Viz.traffic(moves.result(), s, s, "traffic matrix (records sent from each column to each column):")
    Viz.matrix(metaOnly(out), if (afterLabel.nonEmpty) afterLabel else s"after STEP $stepNo")
    out
  }

  // ===============================================================================================
  // Step 6 (Opaque Fig. 4): shift down by r/2 with wrap-around, staying in s columns.
  // ===============================================================================================
  private def shiftDownCyclic(cols: Array[Column], layout: Layout): Array[Column] = {
    val Layout(s, r, _) = layout
    val h = layout.half
    val n = layout.totalSlots
    permute(cols, layout, 6, "shift DOWN by r/2, wrapping around (Fig. 4)",
      s"q = (p + $h) mod $n", p => (p + h) % n,
      explain = Seq(
        s"Every item moves down by r/2 = $h slots. The bottom $h rows of column ${s - 1} wrap around to the top",
        s"of column 0. No column is added and no filler is created: all $s columns keep r = $r items."))
  }

  // ===============================================================================================
  // Step 8 (Opaque Fig. 4): the inverse of the cyclic step 6, applied to the sorted matrix.
  // Same index map as step8Destination in the Jobs version. No sort follows.
  // ===============================================================================================
  private def step8Destination(col: Int, row: Int, r: Int, h: Int, n: Int): Int = {
    // Undo the half exchange that step 7's sort performed on column 0.
    val p = if (col == 0) { if (row < h) row + h else row - h } else col * r + row
    // Shift up by h with wrap-around over the s*r slots.
    java.lang.Math.floorMod(p - h, n)
  }

  private def shiftUpCyclic(cols: Array[Column], layout: Layout): Array[Column] = {
    val Layout(s, r, _) = layout
    val h = layout.half
    val n = layout.totalSlots
    permute(cols, layout, 8, "shift UP by r/2, the inverse of step 6",
      s"q = (p' - $h) mod $n, where p' swaps the two halves of column 0",
      p => step8Destination(p / r, p % r, r, h, n),
      explain = Seq(
        s"Step 6 put the bottom $h rows of column ${s - 1} (the end of the order) above the top $h rows of",
        s"column 0 (the start of the order), and step 7's sort swapped those two halves. Step 8 swaps",
        "them back and moves every item up by r/2 with wrap-around:",
        s"  column 0, row <  $h   ->  top of column 0",
        s"  column 0, row >= $h   ->  bottom of column ${s - 1}",
        "  column j >= 1, top    ->  bottom of column j-1",
        "  column j >= 1, bottom ->  top of column j",
        "Nothing is created or dropped and no fifth sort follows: every slot moves exactly once."),
      afterLabel = "after STEP 8  (FINAL)")
  }

  // ===============================================================================================
  // Step 6: shift down by r/2, introducing the extra column s with the -inf / +inf fillers.
  // Pre-D1 form, kept for reference; run() no longer calls it.
  // ===============================================================================================
  private def shiftDown(cols: Array[Column], layout: Layout, numFields: Int): Array[Column] = {
    val Layout(s, r, _) = layout
    val h = layout.half
    Viz.sub("STEP 6 [shuffle]  -  shift DOWN by r/2, into an extra column s")
    println(s"    index map: q = p + r/2 = p + $h      (no wrap-around: the extra column absorbs the overflow)")
    println(s"    Leighton's shift needs a place for the r/2 items that fall off the bottom, so column")
    println(s"    s = $s is created. The r/2 slots it vacates at the top of column 0 are filled with -inf,")
    println(s"    and the r/2 trailing slots of column $s are filled with +inf. All ${s + 1} columns hold r = $r items.")

    val out = Array.tabulate(s + 1)(_ => (new Array[Long](r), new Array[Array[String]](r)))
    val filler = Array.fill(numFields)("FILLER")
    // Pre-fill the two filler blocks; both sit at fixed, public positions.
    for (i <- 0 until r) {
      if (i < h) { out(0)._1(i) = (NEG_INF_KEY.toLong << 32) | i.toLong; out(0)._2(i) = filler }
      if (i >= h) { out(s)._1(i) = (DUMMY_KEY.toLong << 32) | i.toLong; out(s)._2(i) = filler }
    }
    val moves = scala.collection.mutable.ArrayBuilder.make[(Int, Int)]()
    for (j <- 0 until s; i <- 0 until r) {
      val q = j * r + i + h
      val dc = q / r
      val dr = q % r
      out(dc)._1(dr) = (cols(j)._1(i) & 0xFFFFFFFF00000000L) | dr.toLong
      out(dc)._2(dr) = cols(j)._2(i)
      moves += ((j, dc))
    }
    Viz.traffic(moves.result(), s, s + 1, "traffic matrix (the extra column s only receives):")
    Viz.matrix(metaOnly(out), "after STEP 6", s"${s + 1} columns now; -inf at the head, +inf at the tail")
    out
  }

  // ===============================================================================================
  // Step 8: shift up by r/2, back to s columns.
  // Pre-D1 form, kept for reference; run() no longer calls it.
  // ===============================================================================================
  private def shiftUp(cols: Array[Column], layout: Layout): Array[Column] = {
    val Layout(s, r, _) = layout
    val h = layout.half
    val n = layout.totalSlots
    Viz.sub("STEP 8 [shuffle]  -  shift UP by r/2, back to s columns")
    println(s"    index map: q = p - r/2 = p - $h")
    println(s"    q < 0 drops the leading r/2 items and q >= $n drops the trailing r/2.")
    println(s"    Those two blocks are EXACTLY the -inf and +inf fillers, because step 7 sorted them")
    println(s"    to the head of column 0 and the tail of column $s. Both are dropped by POSITION, so")
    println(s"    this is not a data-dependent filter. ${s + 1}*$r - 2*$h = ${(s + 1) * r - 2 * h} = $n slots survive.")

    val out = Array.tabulate(s)(_ => (new Array[Long](r), new Array[Array[String]](r)))
    var droppedNegInf = 0
    var droppedPosInf = 0
    var droppedReal = 0
    for (j <- 0 until (s + 1); i <- 0 until r) {
      val q = j * r + i - h
      if (q >= 0 && q < n) {
        val dc = q / r
        val dr = q % r
        out(dc)._1(dr) = (cols(j)._1(i) & 0xFFFFFFFF00000000L) | dr.toLong
        out(dc)._2(dr) = cols(j)._2(i)
      } else {
        val key = (cols(j)._1(i) >> 32).toInt
        if (key == NEG_INF_KEY) droppedNegInf += 1
        else if (key == DUMMY_KEY) droppedPosInf += 1
        else droppedReal += 1
      }
    }
    println(f"    dropped: $droppedNegInf%d x -inf, $droppedPosInf%d x +inf, $droppedReal%d real")
    if (droppedReal == 0) println(Console.GREEN + "      => no real record was ever dropped" + Console.RESET)
    else println(Console.RED + "      => BUG: a real record was dropped!" + Console.RESET)
    Viz.matrix(metaOnly(out), "after STEP 8  (FINAL)")
    out
  }

  // ===============================================================================================
  // Run all 8 steps with visualization.
  // ===============================================================================================
  def run(keys: Array[Int], recs: Array[Array[String]], layout: Layout,
          numFields: Int, verboseSort: Boolean): Array[Column] = {
    val Layout(s, r, n) = layout

    Viz.banner("STEP 0  [padding]  -  lay the records out into an s x r matrix (Sec. 5.1.2)")
    println(s"""    "we split these items into s partitions, where each partition has exactly r items
    (with padding if necessary)"

    N  = $n real records
    s  = $s columns   (one per machine; this is also the number of reducers)
    r  = $r rows      (chosen as the smallest multiple of lcm(s,2) that is >= ceil(N/s) = ${math.ceil(n.toDouble / s).toInt}
                        and >= 2(s-1)^2 = ${2 * (s - 1) * (s - 1)})
    s*r = ${s * r} slots  ->  ${s * r - n} padding dummies (+inf)

    Note what did NOT happen: no histogram was built, no key was counted, and the number of
    padding records follows from N and s alone. Opaque has no alpha.""")
    var cols = pad(keys, recs, layout, numFields)
    Viz.matrix(metaOnly(cols), "after STEP 0 (records placed by global index, tail padded with +inf)")

    Viz.banner("STEPS 1-8  -  Leighton's column sort (Opaque Fig. 4)")
    sortColumns(cols, 1, verboseSort)
    cols = permute(cols, layout, 2, "TRANSPOSE: read column by column, write row by row",
                   s"q = (p % $s) * $r + p / $s", p => (p % s) * r + (p / s))
    sortColumns(cols, 3, verboseSort = false)
    cols = permute(cols, layout, 4, "UNTRANSPOSE: the inverse of step 2",
                   s"q = (p % $r) * $s + p / $r", p => (p % r) * s + (p / r))
    sortColumns(cols, 5, verboseSort = false)
    cols = shiftDownCyclic(cols, layout)
    sortColumns(cols, 7, verboseSort = false)
    shiftUpCyclic(cols, layout)
  }
}
