package Opaque

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

object Main {

  def main(args: Array[String]): Unit = {
    // ===============================================================================================
    // 1. Load configuration and data
    val config = OpaqueConfig.load()

    println("==========================================================")
    println("   OPAQUE Oblivious MapReduce Shuffle (Column Sort)       ")
    println("   NSDI'17, Sec. 5.1.1 / 5.1.2 / 5.2.2                    ")
    println("==========================================================")
    println(s"[DataLoader] Reading from ${config.inputFile} ...")

    val (keys, recs, distinctKeys, numFields) = DataLoader.loadCsvData(config.inputFile, config.keyColumnName)
    if (keys.isEmpty) return

    val layout = COLUMNSORT.layoutFor(keys.length, config.numWorkers)

    println("----------------------------------------------------------")
    println(s"[Config] Key Column Name    : ${config.keyColumnName}")
    println(s"[Config] Num Records (N)    : ${keys.length}")
    println(s"[Config] Num Unique Keys    : ${distinctKeys.length}")
    println(s"[Config] Num Workers (s)    : ${layout.s}")
    println(s"[Config] Rows per column(r) : ${layout.r}")
    println(Console.YELLOW + s"[Config] Intra-machine sort : ${config.localSort}" + Console.RESET)
    println(s"[Config] OM_SIZE_RECORDS  : ${config.omSizeRecords}   (Sec. 3.2 oblivious memory; a block is half of it)")
    println(Console.YELLOW + s"[Config] ALPHA / BETA / DELTA: n/a  (Opaque has no padding factor and no histogram)" + Console.RESET)
    println("----------------------------------------------------------")

    println("\n  Input keys in file order:")
    println("    " + keys.mkString(" "))
    println("  True key frequencies (the answer we should recover at the end):")
    val truth = distinctKeys.map(k => (k, keys.count(_ == k)))
    println("    " + truth.map { case (k, c) => s"$k->$c" }.mkString("  "))

    val dateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    println(Console.GREEN + s"\n>>> Program Started at: ${LocalDateTime.now().format(dateFormatter)}" + Console.RESET)
    val startTime = System.nanoTime()

    // ===============================================================================================
    // 2. The Opaque shuffle: Leighton's column sort, 8 steps
    val cols = COLUMNSORT.run(keys, recs, layout, numFields, config.verboseSort)

    // ===============================================================================================
    // 3. What the shuffle guarantees
    Viz.banner("WHAT COLUMN SORT JUST GUARANTEED", Console.GREEN)
    val metaCols = cols.map(_._1)
    Viz.printGlobalOrder(metaCols, "Reading the matrix column by column gives the global order:")

    println()
    println("    1. GLOBAL ORDER. The whole dataset is sorted across the s partitions, so reducer j")
    println("       holds a contiguous, ordered range of the global sequence.")
    println()
    println("    2. PARTITION BALANCE - this is the security property. Sec. 5.1.2:")
    println("       \"after a sort, a partition will have exactly the same number of items as before.")
    println("        Partition balance is required to avoid leaking any information regarding the")
    println("        underlying data's distribution.\"")
    for (j <- cols.indices) {
      val realCount = cols(j)._1.count(m => (m >> 32).toInt != COLUMNSORT.DUMMY_KEY)
      val predicted = layout.realCountOf(j)
      val ok = realCount == predicted
      println(f"       col$j%d: ${cols(j)._1.length}%d slots, $realCount%d real  " +
              f"(public layout predicts min(r, max(0, N - j*r)) = $predicted%d) " +
              (if (ok) Console.GREEN + "OK" + Console.RESET else Console.RED + "MISMATCH" + Console.RESET))
    }
    println()
    println("    3. NO KEY WAS EVER INSPECTED TO ROUTE A RECORD. Every one of the four shuffles moved")
    println("       each item by its CURRENT SLOT INDEX only. That is why all the traffic matrices")
    println("       above are fixed by (s, r) and cannot leak the key distribution - and it is why")
    println("       Opaque needs no alpha, no histogram and no dummy injection.")
    println()
    println("    4. BUT: a group may be SPLIT across partitions. Look at the boundaries above.")
    println("       Sec. 5.1.2: \"records with identical grouping attributes may be split across")
    println("       partitions\". This is the price of balance, and it is why any operator consuming")
    println("       this output needs boundary processing - and why Opaque cannot do a PER-KEY")
    println("       non-associative reduce.")

    // ===============================================================================================
    // 4. Optional: the oblivious aggregation that consumes the sorted output
    var histResult: Array[Array[(Int, Int)]] = null
    if (config.runAggregation) {
      val keyCols = cols.map(_._1.map(m => (m >> 32).toInt))
      histResult = OAGG.run(keyCols)

      Viz.banner("RESULT CHECK", Console.GREEN)
      val got = histResult.flatten.filter(_._1 != COLUMNSORT.DUMMY_KEY).sortBy(_._1)
      println("    Opaque's answer : " + got.map { case (k, c) => s"$k->$c" }.mkString("  "))
      println("    Ground truth    : " + truth.map { case (k, c) => s"$k->$c" }.mkString("  "))
      val same = got.length == truth.length && got.zip(truth).forall { case (a, b) => a == b }
      if (same) println(Console.GREEN + "    => CORRECT: every group counted exactly once, including the one split across partitions." + Console.RESET)
      else println(Console.RED + "    => MISMATCH" + Console.RESET)
    }

    // ===============================================================================================
    val durationMs = (System.nanoTime() - startTime) / 1e6
    println(Console.GREEN + f"\n>>> OPAQUE Walkthrough Finished in $durationMs%.2f ms" + Console.RESET)

    DataLoader.saveColumns(cols, config.inputFile)
    if (histResult != null) DataLoader.saveHistogram(histResult, config.inputFile)

    println("\n==========================================================")
    println("   Cost summary for this run                              ")
    println("==========================================================")
    println(f"  - Network shuffles      : 5   (1 padding layout + 4 column sort rounds)")
    println(f"  - Records moved per round: ${layout.totalSlots}%d")
    println(f"  - Total record movements: ${5 * layout.totalSlots}%d")
    println(f"  - Per-column sorts      : 4   (steps 1, 3, 5, 7)")
    println(f"  - Intra-machine sort    : ${INTRASORT.describe(layout.r)}")
    println("  Compare: Rya and Weave move the data twice (random shuffle + balanced allocation),")
    println("  Opaque moves it five times. That ratio is the whole performance story.")
    println("==========================================================")
  }
}
