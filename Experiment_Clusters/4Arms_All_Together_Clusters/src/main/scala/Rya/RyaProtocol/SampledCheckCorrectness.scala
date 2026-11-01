package Rya

// =================================================================================================
// Correctness checks of the SAMPLED histogram (SAMPLING=true), run after the timed region with
// CHECK_CORRECTNESS=true. They replace checkOHISTGlobal, which compares a k-slot histogram that a
// sampled run does not have; RyaCheckCorrectness.checkOALLOC still runs as before.
// =================================================================================================
object SampledCheckCorrectness {

  private def ok(msg: String): Unit = println(Console.GREEN + s"      [✓] $msg" + Console.RESET)
  private def bad(msg: String): Unit = println(Console.RED + s"      [X] $msg" + Console.RESET)

  /** h-hat as the weavers computed it, recomputed on the driver from the same concatenation. */
  def hHat(d: SampledDiag): Array[Long] = SampledHistogram.globalHistogram(d.concat.clone())

  // ===============================================================================================
  // Steps 3.1 - 3.3: local histograms, h-hat, Next-Fit
  // ===============================================================================================
  def checkHistogram(inKeys: Array[Int], d: SampledDiag): Unit = {
    import SampledHistogram._
    val w = d.numWeavers
    // Every weaver keeps each of its n_w pairs with probability beta (RyaProtocolSampling 3.1): |L~_y| ~ Bin(n_w, beta).
    val expectSamples = d.sampleSizes.map(_.toLong).sum
    val real = d.concat.filter(_ != DUMMY)

    // S1: the local histograms count exactly the sum_y |L~_y| sampled pairs, and have that many entries when padded
    //     (one entry per sampled pair); every |L~_y| lies within 6 standard deviations of beta * n_w.
    val total = real.map(e => countOf(e).toLong).sum
    val lenOk = !d.histPadding || d.concat.length.toLong == expectSamples
    val zs = (0 until w).map { y =>
      val mean = d.beta * d.weaverSizes(y)
      val sd = math.sqrt(d.weaverSizes(y) * d.beta * (1.0 - d.beta))
      if (sd == 0.0) (if (d.sampleSizes(y) == mean) 0.0 else Double.PositiveInfinity) else (d.sampleSizes(y) - mean) / sd
    }
    val sizesOk = zs.forall(z => math.abs(z) <= 6.0)
    if (total == expectSamples && lenOk && sizesOk)
      ok(s"Sampled Check 1 Passed: the local histograms count sum_y |L~_y| = $total sampled pairs" +
         (if (d.histPadding) " in as many entries" else s" in ${d.concat.length} unpadded entries") +
         f"; |L~_y| = ${d.sampleSizes.mkString("[", ", ", "]")}, max |z| vs beta * n_w = ${zs.map(math.abs).max}%.2f.")
    else bad(s"Sampled Check 1 Failed: $total sampled pairs (expected $expectSamples), ${d.concat.length} entries " +
             s"(padded: ${d.histPadding}), |L~_y| = ${d.sampleSizes.mkString(",")} for n_w = ${d.weaverSizes.mkString(",")}.")

    // S2: h-hat (OSORT + count) equals a plain merge of the local histograms: its real entries, in array order,
    //     are the distinct sampled keys in increasing key order with their summed counts; every other entry is
    //     a dummy, and the length is that of the concatenation.
    val ref = scala.collection.mutable.HashMap[Int, Long]()
    for (e <- real) ref(keyOf(e)) = ref.getOrElse(keyOf(e), 0L) + countOf(e)
    val refSorted = ref.toArray.sortBy(_._1)
    val h = hHat(d)
    val hReal = h.filter(_ != DUMMY)
    val nReal = hReal.length
    val lenOk2 = h.length == d.concat.length
    val same = nReal == refSorted.length && (0 until nReal).forall(i => keyOf(hReal(i)) == refSorted(i)._1 && countOf(hReal(i)) == refSorted(i)._2)
    if (same && lenOk2) ok(s"Sampled Check 2 Passed: h-hat holds the $nReal sampled keys in key order with their summed counts, " +
                           s"dummies between them (${h.length - nReal} dummies, not compacted).")
    else bad(s"Sampled Check 2 Failed: h-hat differs from the plain merge (reals $nReal vs ${refSorted.length}, length ${h.length} vs ${d.concat.length}).")

    // S3: every sampled key is an input key.
    val inSet = new java.util.HashSet[Integer](); inKeys.foreach(k => inSet.add(k))
    val foreign = refSorted.count { case (k, _) => !inSet.contains(k) }
    if (foreign == 0) ok(s"Sampled Check 3 Passed: all ${refSorted.length} sampled keys occur in the input (${inSet.size} distinct input keys).")
    else bad(s"Sampled Check 3 Failed: $foreign sampled keys do not occur in the input.")

    // S4: the driver's Next-Fit on h-hat gives the last_key the weavers used.
    val lk = nextFit(h, d.beta, d.lastKey.length, d.capacity)
    if (java.util.Arrays.equals(lk, d.lastKey)) ok(s"Sampled Check 4 Passed: Next-Fit last_key = ${d.lastKey.mkString("[", ", ", "]")}")
    else bad(s"Sampled Check 4 Failed: driver last_key ${lk.mkString(",")} vs weavers ${d.lastKey.mkString(",")}")
  }

  // (The check of the job histogram-k=n, checkSamplingHistogram, moved to JobsCheckCorrectness.checkHistogramKn,
  //  2026-10-26.)

  // ===============================================================================================
  // Step 3.4: allocation. finalPartitions(j) = the keys reducer j received (Int.MaxValue = dummy).
  // ===============================================================================================
  def checkAllocation(finalPartitions: Array[Array[Int]], realCounts: Array[Int], d: SampledDiag): Unit = {
    import SampledHistogram._
    val r = finalPartitions.length
    val reals = finalPartitions.map(_.count(_ != Int.MaxValue))

    // A1: real_counts (what Global Median locates the median with) are the reals each reducer received.
    if (java.util.Arrays.equals(reals, realCounts)) ok(s"Sampled Check 5 Passed: real_counts ${realCounts.mkString("[", ", ", "]")} match the reducers' reals.")
    else bad(s"Sampled Check 5 Failed: real_counts ${realCounts.mkString(",")} vs received ${reals.mkString(",")}")

    // A2: every reducer receives exactly d.quotaTotal pairs, real or dummy (w * C~(lambda), or n_r).
    val sizes = finalPartitions.map(_.length)
    if (sizes.forall(_ == d.quotaTotal)) ok(s"Sampled Check 6 Passed: every reducer received exactly ${d.quotaTotal} pairs.")
    else bad(s"Sampled Check 6 Failed: reducer sizes ${sizes.mkString(",")}, expected ${d.quotaTotal} each.")

    // A3: key ranges: reducer j holds only keys in (last_key(j-1), last_key(j)], so the order holds across reducers.
    var rangeOk = true
    for (j <- 0 until r; k <- finalPartitions(j) if k != Int.MaxValue) {
      val lo = if (j == 0) Long.MinValue else d.lastKey(j - 1).toLong
      if (!(k.toLong > lo && k <= d.lastKey(j))) rangeOk = false
    }
    if (rangeOk) ok("Sampled Check 7 Passed: reducer j holds only keys in (last_key(j-1), last_key(j)]: the key order holds across reducers.")
    else bad("Sampled Check 7 Failed: a key lies outside its reducer's range.")

    // Info: estimated (h-hat, scaled) against actual reals, and how close the fullest reducer came to its quota.
    val h = hHat(d)
    val est = new Array[Long](r)
    for (e <- h if e != DUMMY) {
      val k = keyOf(e)
      var j = 0
      while (j < r && k > d.lastKey(j)) j += 1
      est(math.min(j, r - 1)) += scaled(countOf(e), d.beta)
    }
    val worst = (0 until r).map(j => realCounts(j).toDouble / d.quotaTotal).max
    println(f"      [i] reals per reducer, estimated from h-hat -> actual: " +
            (0 until r).map(j => s"${est(j)}->${realCounts(j)}").mkString(", ") +
            f"; capacity ${d.capacity}, quota ${d.quotaTotal}; fullest reducer at ${worst * 100}%.1f%% of its quota")
  }
}
