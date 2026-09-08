package Opaque

/**
 * Correctness checks for the Opaque column sort shuffle.
 *
 * These are deliberately NOT the Weave / Rya checks. Weave's checkALLOC and Rya's checkOALLOC both
 * assert key atomicity ("all keys are strictly isolated to a single Reducer"), which is an invariant
 * of next-fit allocation. Opaque does not have it and must not be judged by it: Sec. 5.1.2 states
 * that "records with identical grouping attributes may be split across partitions".
 *
 * What Opaque DOES guarantee, and what is checked here:
 *   1. Content conservation  - every real record survives exactly once.
 *   2. Global sortedness     - reading the partitions in index order yields a non-decreasing key
 *                              sequence, which is the defining property of column sort.
 *   3. Partition balance     - every partition holds exactly r slots. Sec. 5.1.2: "after a sort, a
 *                              partition will have exactly the same number of items as before.
 *                              Partition balance is required to avoid leaking any information
 *                              regarding the underlying data's distribution."
 *   4. Dummy placement       - all padding dummies sit at the global tail, so the number of real
 *                              records per partition is the public, deterministic value derived
 *                              from N and r alone.
 */
object OpaqueCheckCorrectness {

  final val DUMMY_KEY: Int = Int.MaxValue

  // ======================================================================================================
  // Correctness check for the column sort shuffle.
  //   finalPartitions(i) = the keys held by reducer i, in order.
  //   origKeys           = the keys of the original input records.
  // ======================================================================================================
  def checkColumnSort(
      finalPartitions: Array[Array[Int]],
      origKeys: Array[Int],
      layout: COLUMNSORT.Layout
  ): Unit = {

    var passed = true
    val s = finalPartitions.length

    // ------------------------------------------------------------------
    // Check 1: Content Conservation
    // ------------------------------------------------------------------
    val origSorted = origKeys.clone()
    java.util.Arrays.sort(origSorted)
    val distSorted = finalPartitions.flatMap(p => p.filter(_ != DUMMY_KEY))
    java.util.Arrays.sort(distSorted)

    if (java.util.Arrays.equals(origSorted, distSorted)) {
      println(Console.GREEN + s"      [✓] Check 1 Passed: Content Conservation. All ${origKeys.length} real records survive exactly once." + Console.RESET)
    } else {
      println(Console.RED + s"      [X] Check 1 Failed: Expected ${origSorted.length} real records, found ${distSorted.length}; multiset mismatch." + Console.RESET)
      passed = false
    }

    // ------------------------------------------------------------------
    // Check 2: Global Sortedness across partitions in index order
    // ------------------------------------------------------------------
    var sortedOk = true
    var prev = Int.MinValue
    var firstBadPart = -1
    for (p <- 0 until s) {
      val keys = finalPartitions(p)
      var i = 0
      while (i < keys.length) {
        if (keys(i) < prev) {
          if (firstBadPart == -1) firstBadPart = p
          sortedOk = false
        }
        prev = keys(i)
        i += 1
      }
    }
    if (sortedOk) {
      println(Console.GREEN + "      [✓] Check 2 Passed: Column sort output is globally sorted in partition order." + Console.RESET)
    } else {
      println(Console.RED + s"      [X] Check 2 Failed: Global order broken, first violation in partition $firstBadPart." + Console.RESET)
      passed = false
    }

    // ------------------------------------------------------------------
    // Check 3: Partition Balance (Opaque Sec. 5.1.2, the security property)
    // ------------------------------------------------------------------
    val sizes = finalPartitions.map(_.length)
    val balanced = sizes.forall(_ == layout.r) && s == layout.s
    if (balanced) {
      println(Console.GREEN + s"      [✓] Check 3 Passed: Partition balance preserved. All ${layout.s} partitions hold exactly ${layout.r} slots." + Console.RESET)
    } else {
      println(Console.RED + s"      [X] Check 3 Failed: Expected ${layout.s} partitions of ${layout.r} slots, got sizes ${sizes.mkString(",")}." + Console.RESET)
      passed = false
    }

    // ------------------------------------------------------------------
    // Check 4: Dummy Placement. All dummies must be at the global tail, so the real count of every
    // partition equals the public value layout.realCountOf(p).
    // ------------------------------------------------------------------
    var placementOk = true
    for (p <- 0 until s) {
      val realCount = finalPartitions(p).count(_ != DUMMY_KEY)
      val expected = layout.realCountOf(p)
      if (realCount != expected) {
        println(Console.RED + s"      [X] Check 4 Failed: Partition $p holds $realCount real records, public layout predicts $expected." + Console.RESET)
        placementOk = false
      }
    }
    if (placementOk) {
      println(Console.GREEN + "      [✓] Check 4 Passed: Every partition's real record count matches the public layout (dummies all at the tail)." + Console.RESET)
    } else passed = false

    if (passed) {
      println(Console.GREEN + "      [✓] Column sort verification PASSED." + Console.RESET)
    } else {
      println(Console.RED + "      [X] Column sort verification FAILED." + Console.RESET)
    }
  }
  // ======================================================================================================
}
