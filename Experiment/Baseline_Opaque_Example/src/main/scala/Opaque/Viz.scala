package Opaque

/**
 * Pretty-printing helpers for the Opaque walkthrough.
 *
 * Column sort operates on an s x r matrix, so everything here prints that matrix the same way
 * Opaque's Figure 4 draws it: one text column per machine, one text row per slot. Reading the
 * matrix COLUMN BY COLUMN gives the global order, which is the invariant every step maintains.
 */
object Viz {

  val CELL = 7

  /** Render one packed meta cell. Special keys get symbols so the fillers stand out. */
  def cell(meta: Long): String = {
    val key = (meta >> 32).toInt
    if (key == COLUMNSORT.DUMMY_KEY) "  +inf"
    else if (key == COLUMNSORT.NEG_INF_KEY) "  -inf"
    else f"$key%5d"
  }

  /** Same, but marks which cells are real payload versus padding. */
  def cellTagged(meta: Long): String = {
    val key = (meta >> 32).toInt
    if (key == COLUMNSORT.DUMMY_KEY) " +inf "
    else if (key == COLUMNSORT.NEG_INF_KEY) " -inf "
    else f"$key%5d "
  }

  def rule(n: Int): String = "-" * n

  def banner(title: String, color: String = Console.MAGENTA): Unit = {
    val line = "=" * 78
    println(color + s"\n$line")
    println(s"  $title")
    println(line + Console.RESET)
  }

  def sub(title: String, color: String = Console.CYAN): Unit =
    println(color + s"\n  ---- $title " + rule(math.max(0, 68 - title.length)) + Console.RESET)

  /**
   * Print the matrix. `cols(j)(i)` is the packed meta of row i in column j.
   * `highlight` optionally marks cells (e.g. the ones a step just moved).
   */
  def matrix(cols: Array[Array[Long]], label: String, note: String = ""): Unit = {
    val s = cols.length
    val r = if (s == 0) 0 else cols(0).length
    println()
    println(s"    $label" + (if (note.nonEmpty) s"   ($note)" else ""))
    print("        ")
    for (j <- 0 until s) print(f"  col$j%-2d ")
    println()
    print("        ")
    for (_ <- 0 until s) print(" ------")
    println()
    for (i <- 0 until r) {
      print(f"    r$i%-3d|")
      for (j <- 0 until s) print(cell(cols(j)(i)) + " ")
      println()
    }
    print("        ")
    for (_ <- 0 until s) print(" ------")
    println()
  }

  /** Read the matrix in column-major order, which is the global order column sort maintains. */
  def globalOrder(cols: Array[Array[Long]]): Array[Int] = {
    val out = scala.collection.mutable.ArrayBuilder.make[Int]()
    for (j <- cols.indices; i <- cols(j).indices) out += (cols(j)(i) >> 32).toInt
    out.result()
  }

  def printGlobalOrder(cols: Array[Array[Long]], label: String): Unit = {
    val keys = globalOrder(cols)
    val txt = keys.map { k =>
      if (k == COLUMNSORT.DUMMY_KEY) "+inf"
      else if (k == COLUMNSORT.NEG_INF_KEY) "-inf"
      else k.toString
    }.mkString(" ")
    println(s"    $label")
    println(s"      $txt")
    var sorted = true
    var p = Int.MinValue
    for (k <- keys) { if (k < p) sorted = false; p = k }
    if (sorted) println(Console.GREEN + "      => globally sorted" + Console.RESET)
    else println(Console.YELLOW + "      => NOT yet globally sorted (expected before the last step)" + Console.RESET)
  }

  /**
   * The traffic matrix of a shuffle: how many records move from column i to column j.
   *
   * This is the single most important picture in the whole walkthrough. Every entry is a function
   * of the public geometry (s, r) alone, never of the keys, which is exactly why Opaque's network
   * traffic cannot leak the data distribution.
   */
  def traffic(moves: Array[(Int, Int)], srcCols: Int, dstCols: Int, label: String): Unit = {
    val m = Array.ofDim[Int](srcCols, dstCols)
    for ((from, to) <- moves) m(from)(to) += 1
    println()
    println(s"    $label")
    print("           ")
    for (j <- 0 until dstCols) print(f"->col$j%-2d ")
    println("  total")
    for (i <- 0 until srcCols) {
      print(f"    col$i%-2d   ")
      var tot = 0
      for (j <- 0 until dstCols) { print(f"${m(i)(j)}%5d  "); tot += m(i)(j) }
      println(f"  $tot%5d")
    }
    print("    total  ")
    for (j <- 0 until dstCols) {
      var tot = 0
      for (i <- 0 until srcCols) tot += m(i)(j)
      print(f"  $tot%5d")
    }
    println()
    println(Console.GREEN + "      => every entry depends only on (s, r); no key was ever inspected" + Console.RESET)
  }

  /** Show a handful of individual moves so the index map is concrete. */
  def sampleMoves(detail: Array[(Int, Int, Int, Int, Long)], label: String, limit: Int = 8): Unit = {
    println(s"    $label  (first ${math.min(limit, detail.length)} of ${detail.length})")
    detail.take(limit).foreach { case (sc, sr, dc, dr, meta) =>
      println(f"      (col$sc%d,r$sr%-2d) key=${cell(meta).trim}%-5s  ->  (col$dc%d,r$dr%-2d)")
    }
    if (detail.length > limit) println(f"      ... ${detail.length - limit}%d more")
  }
}
