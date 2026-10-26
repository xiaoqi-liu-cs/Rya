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
    val expectSamples = (0 until w).map(i => sampleSize(d.beta, weaverSize(d.nGlobalTotal, w, i)).toLong).sum
    val real = d.concat.filter(_ != DUMMY)

    // S1: the local histograms hold exactly the s_w samples, and have the public length w * P when padded.
    val total = real.map(e => countOf(e).toLong).sum
    val lenOk = !d.histPadding || d.concat.length == w * d.padLocal
    if (total == expectSamples && lenOk)
      ok(s"Sampled Check 1 Passed: the local histograms count sum_w s_w = $total samples" +
         (if (d.histPadding) s", padded to w * P = ${w * d.padLocal} entries." else s" in ${d.concat.length} unpadded entries."))
    else bad(s"Sampled Check 1 Failed: $total samples (expected $expectSamples), ${d.concat.length} entries (padded: ${d.histPadding}, P = ${d.padLocal}).")

    // S2: h-hat (OSORT + count + OCompact) equals a plain merge of the local histograms, in key order,
    //     reals first. This also shows that OCompact kept the sorted order.
    val ref = scala.collection.mutable.HashMap[Int, Long]()
    for (e <- real) ref(keyOf(e)) = ref.getOrElse(keyOf(e), 0L) + countOf(e)
    val refSorted = ref.toArray.sortBy(_._1)
    val h = hHat(d)
    val nReal = h.indexWhere(_ == DUMMY) match { case -1 => h.length; case i => i }
    val tailDummies = h.drop(nReal).forall(_ == DUMMY)
    val same = nReal == refSorted.length && (0 until nReal).forall(i => keyOf(h(i)) == refSorted(i)._1 && countOf(h(i)) == refSorted(i)._2)
    if (same && tailDummies) ok(s"Sampled Check 2 Passed: h-hat holds the $nReal sampled keys in key order with their summed counts, dummies behind.")
    else bad(s"Sampled Check 2 Failed: h-hat differs from the plain merge (reals $nReal vs ${refSorted.length}, dummies behind: $tailDummies).")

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

  // ===============================================================================================
  // Job samplinghistogram: the reducers' (key, Array(key, count)) rows against the input keys.
  // ===============================================================================================
  def checkSamplingHistogram(jobResultRDD: org.apache.spark.rdd.RDD[(Int, Array[String])], inKeys: Array[Int]): Unit = {
    println("\n      [Check Correctness] Validating Sampling Histogram Result (reducers' rows)...")
    val parts = jobResultRDD.glom().collect()
    val real = parts.flatMap(_.filter(_._1 != Int.MaxValue))
    val expected = inKeys.groupBy(identity).map { case (k, a) => (k, a.length) }

    // H1: the counts sum to n.
    val total = real.map(_._2(1).toLong).sum
    if (total == inKeys.length.toLong) ok(s"Sampling Histogram Check 1 Passed: the counts sum to n = $total.")
    else bad(s"Sampling Histogram Check 1 Failed: the counts sum to $total, expected ${inKeys.length}.")

    // H2: every distinct input key is emitted exactly once, across all reducers.
    val keys = real.map(_._1)
    val dup = keys.length - keys.distinct.length
    if (dup == 0 && keys.length == expected.size && keys.forall(expected.contains))
      ok(s"Sampling Histogram Check 2 Passed: ${keys.length} distinct keys, each emitted exactly once.")
    else bad(s"Sampling Histogram Check 2 Failed: expected ${expected.size} keys, got ${keys.length} rows ($dup duplicates).")

    // H3: every key carries exactly its input frequency.
    val wrong = real.count { case (k, row) => expected.getOrElse(k, -1) != row(1).toInt }
    if (wrong == 0) ok("Sampling Histogram Check 3 Passed: every key's count equals its input frequency.")
    else bad(s"Sampling Histogram Check 3 Failed: $wrong key(s) carry a wrong count.")

    // H4: each reducer emits its real rows first, in key order, and as many rows as it received pairs.
    val ordered = parts.forall { p =>
      val r = p.takeWhile(_._1 != Int.MaxValue)
      p.drop(r.length).forall(_._1 == Int.MaxValue) && r.indices.drop(1).forall(i => r(i - 1)._1 < r(i)._1)
    }
    if (ordered) ok(s"Sampling Histogram Check 4 Passed: per reducer, real rows first in key order (rows per reducer: ${parts.map(_.length).mkString(", ")}).")
    else bad("Sampling Histogram Check 4 Failed: a reducer's rows are not real-first in key order.")
  }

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

    // A2: every reducer receives exactly n_r pairs, real or dummy.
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
