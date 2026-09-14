package Opaque

/**
 * Opaque's distributed oblivious aggregation (group-by COUNT), WITH VISUALIZATION.
 * STRICTLY FOLLOWS OPAQUE (NSDI'17) Sec. 5.2.2 "High-cardinality aggregation" and Figure 5.
 *
 * WHY THIS OPERATOR EXISTS AT ALL
 *   Column sort keeps every partition at exactly r items, and that balance is Opaque's whole
 *   security argument. But balance is incompatible with keeping a group together - Sec. 5.1.2:
 *     "balanced partitioning is incompatible with co-locating all records of a given group. Instead,
 *      records with identical grouping attributes may be split across partitions. Operators that
 *      consume the output of column sort must therefore be able to transfer information between
 *      adjacent partitions obliviously and efficiently."
 *   Stages 2-4 below are exactly that machinery. This is also the reason Opaque cannot do a
 *   PER-KEY non-associative reduce: the only thing passed across a boundary is a fixed-size partial
 *   aggregate, which works for count/sum/min/max but cannot summarise a prefix for, say, a per-key
 *   median.
 */

/** Stage 2 statistics for one partition (Fig. 5: first row, last row, partial aggregate R_i). */
case class Boundary(partIdx: Int, firstKey: Int, lastKey: Int, lastCount: Int, isEmpty: Boolean)

/** Stage 3 output handed to a partition: the running total of the group open at its left edge. */
case class GPA(key: Int, count: Int, isDummy: Boolean)

object OAGG {

  final val DUMMY_KEY: Int = Int.MaxValue

  private def show(k: Int): String = if (k == DUMMY_KEY) "+inf" else k.toString

  // ===============================================================================================
  // Stage 2 [per-partition scan 1]
  // ===============================================================================================
  def stage2(cols: Array[Array[Int]]): Array[Boundary] = {
    Viz.sub("STAGE 2 [per-partition scan 1]  -  gather one fixed-size statistics record per partition")
    println("""    "Each worker scans its partition once to gather some statistics, which include the
     partition's first and last rows, as well as partial aggregates of the last group in
     this partition." """)

    val out = cols.zipWithIndex.map { case (keys, p) =>
      var firstKey = DUMMY_KEY
      var lastKey = DUMMY_KEY
      var lastCount = 0
      var seenReal = false
      for (key <- keys) {
        if (key != DUMMY_KEY) {
          if (!seenReal) { firstKey = key; seenReal = true; lastKey = key; lastCount = 1 }
          else if (key == lastKey) lastCount += 1
          else { lastKey = key; lastCount = 1 }
        }
      }
      Boundary(p, firstKey, lastKey, lastCount, !seenReal)
    }

    println()
    println("      partition | first | last  | partial aggregate of the last group")
    println("      ----------+-------+-------+------------------------------------")
    out.foreach { b =>
      println(f"      P${b.partIdx}%-8d  | ${show(b.firstKey)}%-5s | ${show(b.lastKey)}%-5s | R${b.partIdx}%d = (${show(b.lastKey)}%s, ${b.lastCount}%d)")
    }
    println(Console.GREEN + "      => exactly ONE fixed-size record leaves each worker, whatever the data looks like" + Console.RESET)
    out
  }

  // ===============================================================================================
  // Stage 3 [boundary processing]
  // ===============================================================================================
  def stage3(boundaries: Array[Boundary]): Array[GPA] = {
    Viz.sub("STAGE 3 [boundary processing]  -  one worker turns the statistics into one GPA per partition")
    println("""    "All of the statistics from stage 2 are collected into a single partition. The worker
     assigned this partition will scan all of the statistics and compute one global partial
     aggregate (GPA) per partition. Each partition's GPA should be given to the next
     partition. The first partition always receives a dummy GPA." """)

    val s = boundaries.length
    val gpa = new Array[GPA](s)
    if (s > 0) gpa(0) = GPA(DUMMY_KEY, 0, isDummy = true)
    var carryKey = DUMMY_KEY
    var carryCount = 0
    var i = 0
    while (i < s - 1) {
      val b = boundaries(i)
      if (b.isEmpty) { /* an empty partition passes the carry through untouched */ }
      else if (b.lastKey == carryKey) carryCount += b.lastCount
      else { carryKey = b.lastKey; carryCount = b.lastCount }
      gpa(i + 1) = if (carryKey == DUMMY_KEY) GPA(DUMMY_KEY, 0, isDummy = true)
                   else GPA(carryKey, carryCount, isDummy = false)
      i += 1
    }

    println()
    gpa.zipWithIndex.foreach { case (g, p) =>
      if (g == null || g.isDummy) println(f"      P$p%d receives GPA = dummy        (nothing is open at its left edge)")
      else println(f"      P$p%d receives GPA = (${show(g.key)}%s, ${g.count}%d)   (group ${show(g.key)}%s already has ${g.count}%d records to its left)")
    }
    gpa
  }

  // ===============================================================================================
  // Stage 4 [per-partition scan 2] + Stage 5 [sort]
  // ===============================================================================================
  def stage4and5(cols: Array[Array[Int]], boundaries: Array[Boundary], gpa: Array[GPA]): Array[Array[(Int, Int)]] = {
    Viz.sub("STAGE 4 [per-partition scan 2]  -  one output row per input row, dummies marked -1")
    println("""    "Each partition receives a GPA, which will be used to produce the final aggregation
     results. [...] one record needs to be output for every input record, and output rows are
     marked as dummy if necessary (e.g., returning -1 for the count result)."

    A group's total is emitted at the LAST row of that group, and only if this partition owns
    that last row. If the group continues into the next partition, the later partition owns it.""")

    val s = cols.length
    val result = new Array[Array[(Int, Int)]](s)

    for (p <- 0 until s) {
      val keys = cols(p)
      var nextFirstKey = DUMMY_KEY
      var j = p + 1
      while (j < s) { if (!boundaries(j).isEmpty && nextFirstKey == DUMMY_KEY) nextFirstKey = boundaries(j).firstKey; j += 1 }
      val myGpa = if (gpa(p) != null) gpa(p) else GPA(DUMMY_KEY, 0, isDummy = true)

      val out = scala.collection.mutable.ArrayBuffer[(Int, Int)]()
      var curKey = DUMMY_KEY
      var curCount = 0
      var started = false
      var pending: (Int, Int) = null

      for (key <- keys) {
        val isReal = key != DUMMY_KEY
        if (isReal && !started) {
          started = true; curKey = key
          curCount = if (!myGpa.isDummy && myGpa.key == key) myGpa.count + 1 else 1
        } else if (isReal && key == curKey) curCount += 1
        else if (isReal) { pending = (curKey, curCount); curKey = key; curCount = 1 }

        if (pending != null) { out += pending; pending = null }
        else out += ((DUMMY_KEY, -1))
      }

      var arr = out.toArray
      val owns = started && curKey != nextFirstKey
      if (owns) {
        var placed = false
        var i = 0
        while (i < arr.length && !placed) {
          if (arr(i)._1 == DUMMY_KEY) { arr(i) = (curKey, curCount); placed = true }
          i += 1
        }
      }

      println()
      println(f"      P$p%d: GPA = ${if (myGpa.isDummy) "dummy" else s"(${show(myGpa.key)}, ${myGpa.count})"}%-12s  " +
              f"trailing group = ${show(curKey)}%-5s  next partition starts with ${show(nextFirstKey)}%-5s")
      println(f"          -> trailing group ${show(curKey)}%s is " +
              (if (owns) Console.GREEN + "OWNED here, so its total is emitted" + Console.RESET
               else Console.YELLOW + "CONTINUED next door, so it is NOT emitted here" + Console.RESET))
      print("          rows in : ")
      println(keys.map(show).mkString(" "))
      print("          rows out: ")
      println(arr.map { case (k, c) => if (k == DUMMY_KEY) "(dummy,-1)" else s"(${show(k)},$c)" }.mkString(" "))

      // Stage 5: order by key, which sinks every dummy (key = +inf) to the tail.
      arr = arr.sortBy(_._1)
      result(p) = arr
    }

    Viz.sub("STAGE 5 [sort]  -  sink the dummy rows to the tail of each partition")
    println("""    "Obliviously sort the dummy records after the real records, and filter out the dummies."

    The sort is performed; the FILTER is not. Dropping the dummies would make each partition's
    output volume data-dependent, which is exactly what Opaque's own oblivious pad mode forbids
    (Sec. 5.3: "never reduce the output size of a relational operator until the end of the
    query"). Every partition still returns exactly as many rows as it received.""")
    for (p <- 0 until s) {
      print(f"      P$p%d: ")
      println(result(p).map { case (k, c) => if (k == DUMMY_KEY) "(dummy,-1)" else s"(${show(k)},$c)" }.mkString(" "))
    }
    result
  }

  // ===============================================================================================
  def run(cols: Array[Array[Int]]): Array[Array[(Int, Int)]] = {
    Viz.banner("OBLIVIOUS AGGREGATION  -  HistogramCount over the column-sorted output (Sec. 5.2.2)")
    println("""    Stage 1 of the paper's algorithm is "Obliviously sort all records based on the grouping
    attributes" - the column sort above already did it, so this job runs stages 2 to 5.""")
    val boundaries = stage2(cols)
    val gpa = stage3(boundaries)
    stage4and5(cols, boundaries, gpa)
  }
}
