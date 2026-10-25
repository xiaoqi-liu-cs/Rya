package Rya

// ===============================================================================================
// NUM_UNIQUE_KEYS: the PUBLIC bound k on the number of distinct keys.
//
// OHIST and Sort+Align both return a histogram of length k, and OALLOC reads that histogram.
// Without this option RyaJobs obtains k by one extra pass over the input (distinct().count())
// before the timed region starts. The option lets the run declare k instead:
//
//   "auto", "0" or empty : count the distinct keys of the input, as before
//   "=n"                 : k = n, the number of input records, a valid bound for every input
//   "=n/<d>"             : k = ceil(n / d)
//   "<integer>"          : k = that integer
//
// One value applies to every file of INPUT_FILES; a comma-separated list gives one value per file,
// in the same order as INPUT_FILES (like KEY_COLUMN_NAMES).
//
// A declared k must cover the key domain: Rya maps the keys to [0, k), so every key must be < k.
// A smaller k loses or misplaces counts. checkHistogramSum, run after every run, catches lost
// counts only: OHIST can misplace the counts of keys >= k into other slots and keep the sum at n.
// checkGlobalHistogram checks the histogram key by key when CHECK_CORRECTNESS=true.
//
// JobsFunctions.publicKeyBound reads the same property for the per-key median. A single integer
// is the histogram length; any other value makes it fall back to the histogram length, so both
// always use the same k.
// ===============================================================================================
object NumUniqueKeys {

  // Parsed form of one NUM_UNIQUE_KEYS entry.
  private sealed trait Spec
  private case object Auto extends Spec
  private case class FractionOfN(divisor: Int) extends Spec   // "=n" is divisor 1
  private case class Fixed(k: Int) extends Spec

  private def parse(entry: String): Spec = {
    val e = entry.toLowerCase.replace(" ", "")
    if (e.isEmpty || e == "auto" || e == "0") Auto
    else if (e == "=n" || e == "n") FractionOfN(1)
    else if (e.startsWith("=n/") || e.startsWith("n/")) {
      val d = try e.substring(e.indexOf('/') + 1).toInt catch { case _: NumberFormatException => -1 }
      require(d >= 1, s"NUM_UNIQUE_KEYS entry '$entry': the divisor in '=n/<d>' must be a positive integer.")
      FractionOfN(d)
    } else {
      val k = try e.toInt catch { case _: NumberFormatException => -1 }
      require(k >= 1, s"NUM_UNIQUE_KEYS entry '$entry' is not 'auto', '=n', '=n/<d>' or a positive integer.")
      Fixed(k)
    }
  }

  // The raw entries, one per input file.
  private def entries(numFiles: Int): Array[String] = {
    val raw = sys.props.getOrElse("NUM_UNIQUE_KEYS", "")
    val parts = (if (raw == null) "" else raw).split(",", -1).map(_.trim)
    if (parts.length == 1) Array.fill(numFiles)(parts(0))
    else {
      require(parts.length == numFiles,
        s"NUM_UNIQUE_KEYS has ${parts.length} entries but INPUT_FILES has $numFiles files: give one value, or one per file.")
      parts
    }
  }

  /** Parses every entry once, so that a typo stops the run before the first experiment. */
  def validate(numFiles: Int): Unit = entries(numFiles).foreach(parse)

  /**
   * Resolves k for the file at `fileIdx`. `countDistinct` is evaluated only in auto mode, so a
   * declared k skips the distinct-key scan. Returns (k, a short description for the log).
   */
  def resolve(fileIdx: Int, numFiles: Int, n: Int, countDistinct: => Int): (Int, String) =
    parse(entries(numFiles)(fileIdx)) match {
      case Auto           => (countDistinct, "auto: distinct keys counted by one scan of the input")
      case FractionOfN(1) => (n, "=n: the number of input records, no scan")
      case FractionOfN(d) => (math.max(1, ((n.toLong + d - 1) / d).toInt), s"=n/$d: ceil(n / $d), no scan")
      case Fixed(k)       => (k, "declared value, no scan")
    }

  /** True when the entry for `fileIdx` declares k instead of counting it. */
  def isDeclared(fileIdx: Int, numFiles: Int): Boolean = parse(entries(numFiles)(fileIdx)) != Auto

  /**
   * Driver-side check for a declared k, run after the timed region: the histogram must count all
   * n records. It reads only the global histogram, which the trusted driver already holds.
   * A sum below n proves that k is too small; a sum of n does not prove k is large enough, since
   * OHIST can move the counts of keys >= k into other slots (CHECK_CORRECTNESS=true catches that).
   */
  def checkHistogramSum(globalHistogram: Array[Int], n: Int): Unit = {
    var sum = 0L
    var i = 0
    while (i < globalHistogram.length) { sum += globalHistogram(i); i += 1 }
    if (sum == n)
      println(s"      [NUM_UNIQUE_KEYS] the histogram over k = ${globalHistogram.length} keys sums to n = $n " +
              "(necessary, not sufficient: CHECK_CORRECTNESS=true verifies every key).")
    else
      println(Console.RED + s"      [X] NUM_UNIQUE_KEYS: the histogram over k = ${globalHistogram.length} keys counts $sum of $n records. " +
              "k is smaller than the key domain: set a larger value, '=n' or 'auto'." + Console.RESET)
  }

  /**
   * Correctness check of the global histogram when its length k differs from the number of
   * distinct keys: H(j) must equal the number of input records with key j for every j in [0, k),
   * so the keys absent from the input must have count 0, and no key may lie outside [0, k).
   * RyaCheckCorrectness.checkOHISTGlobal assumes k == number of distinct keys and is still used
   * whenever the two are equal.
   */
  def checkGlobalHistogram(allKeys: Array[Int], globalHistogram: Array[Int]): Unit = {
    val k = globalHistogram.length
    val trueCounts = new Array[Long](k)
    var outside = 0L
    allKeys.foreach { key => if (key >= 0 && key < k) trueCounts(key) += 1 else outside += 1 }

    var passed = true
    var mismatches = 0
    var present = 0
    var histSum = 0L
    var j = 0
    while (j < k) {
      if (trueCounts(j) > 0) present += 1
      histSum += globalHistogram(j)
      if (trueCounts(j) != globalHistogram(j)) {
        if (mismatches < 10)
          println(Console.RED + s"      [X] Global Key $j mismatch: Expected ${trueCounts(j)}, found ${globalHistogram(j)}." + Console.RESET)
        mismatches += 1
        passed = false
      }
      j += 1
    }
    if (mismatches > 10)
      println(Console.RED + s"      [X] ... and ${mismatches - 10} more mismatching keys." + Console.RESET)
    if (outside > 0) {
      println(Console.RED + s"      [X] $outside records have a key outside [0, $k): NUM_UNIQUE_KEYS is too small." + Console.RESET)
      passed = false
    }
    if (histSum != allKeys.length) {
      println(Console.RED + s"      [X] Global Length mismatch: Expected sum ${allKeys.length}, found sum $histSum." + Console.RESET)
      passed = false
    }
    if (passed)
      println(Console.GREEN + s"      [✓] Global Histogram over k = $k keys is strictly CORRECT " +
              s"($present keys occur in the input, the other ${k - present} have count 0)." + Console.RESET)
  }
}
