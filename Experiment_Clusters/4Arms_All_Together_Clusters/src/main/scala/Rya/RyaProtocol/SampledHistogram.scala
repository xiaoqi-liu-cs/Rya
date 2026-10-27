package Rya

// =================================================================================================
// Rya's SAMPLED histogram (SAMPLING=true). Meant for inputs whose number of keys k is not public and is
// declared as k = n (NUM_UNIQUE_KEYS="=n"): there the dense k-slot histogram of OHIST / Sort+Align, and
// the w * k histogram exchange behind it, are replaced by a small sample. Steps (2026-10-26):
//
//   3.1  every weaver samples exactly s_w = ceil(BETA * n_w) of its n_w keys and builds a local histogram of
//        the sample by SAMPLING_METHOD, both with the recursive bitonic sort:
//          "ohist_without_oalign" (default; paper Sec. 5.5 step (2)): OHIST lines 1-8 without OALIGN
//                                 (OHISTWithoutOALIGN): OLABEL + OBINSUM, entry i = final bin RevLex(i);
//          "sort+count":          OSORT the sample, then one scan (Sort+Align's steps 1-2 without
//                                 ReverseOCompact): the last entry of every run of equal keys carries
//                                 (key, run length), every other entry is a dummy.
//        Either way one entry per sampled key slot, the distinct keys with their counts and dummies, padded
//        to P = ceil(BETA * ceil(n/w)) entries; 3.2 - 3.4 cannot tell the two methods apart.
//   3.2  the weavers exchange the local histograms; every weaver concatenates them, OSORTs by key and counts
//        (sums the counts of equal keys: the sum stays in the last entry of each key, the others become dummies
//        in place). No OCompact: the real entries stay in key order with dummies between them, and Next-Fit
//        skips a dummy (count 0 neither adds load nor closes a reducer).
//   3.3  every weaver runs Next-Fit over that global sampled histogram, counts scaled by 1/BETA. A key in
//        the gap between two sampled keys goes to the CURRENT reducer: when Next-Fit closes reducer j at
//        the sampled key k, last_key(j) = k - 1, so every key below k stays on j and the key order across
//        reducers is kept for globalsort / globalmedian. A reducer that is never closed keeps a virtual
//        last key Int.MaxValue - r + j, above every real key.
//   3.4  each weaver counts its own real keys per reducer (r registers) for the per-pair dummies;
//        the balanced allocation itself is OALLOCSampling. Every reducer receives exactly n_r pairs (no
//        DELTA); Next-Fit packs up to sampledCapacity, which reserves room for the sampling error.
//
// One histogram entry is a Long: key in the high 32 bits, count in the low 32 bits. A dummy entry is
// (Int.MaxValue, 0), so it sorts behind every real key. Keys are non-negative (Rya's precondition).
//
// Obliviousness: the sampling decisions read only the PRG and two counters; every scan below has a
// public length (s_w, P, w * P, n_w) and selects with masks; OSORT, OLABEL and OBINSUM are Rya's oblivious
// primitives. With HIST_PADDING=false the lengths w * P become sum_w K_w (K_w = distinct keys in weaver
// w's sample), which is the leak that option accepts.
// =================================================================================================
object SampledHistogram {

  final val DUMMY: Long = Int.MaxValue.toLong << 32
  @inline def keyOf(e: Long): Int = (e >>> 32).toInt
  @inline def countOf(e: Long): Int = (e & 0xFFFFFFFFL).toInt
  @inline private def pack(key: Int, count: Long): Long = (key.toLong << 32) | (count & 0xFFFFFFFFL)

  /**
   * The two sorts of the sampled histogram (the sample, s_w keys; the concatenation, w * P or sum_w K_w entries)
   * have public lengths that are not powers of two by construction, so with OSORT_ALGO=bitonic they always use
   * the recursive bitonic sort, which does not pad. BITONIC_VERSION applies to every other sort (OALLOC, the
   * reducers, the k-slot histograms), whose arrays are powers of two and where the padded sort measured faster.
   */
  private def bitonic: Boolean = sys.props.getOrElse("OSORT_ALGO", "bitonic").toLowerCase == "bitonic"
  private def sortInts(a: Array[Int]): Unit = if (bitonic) RecursiveBitonicSort.sort(a) else OSORT.runOSORT(a)
  private def sortLongs(a: Array[Long]): Unit = if (bitonic) RecursiveBitonicSort.sort(a) else OSORT_KeyCounterPair.runOSORT(a)

  /** s = ceil(beta * n), at most n: the PUBLIC sample size of a weaver holding n keys. */
  def sampleSize(beta: Double, n: Int): Int = math.min(n, math.ceil(beta * n).toInt)

  /** Pairs weaver wIdx receives from Step 1's round-robin: ceil((n - wIdx) / w). PUBLIC. */
  def weaverSize(n: Int, numWeavers: Int, wIdx: Int): Int = (n - wIdx + numWeavers - 1) / numWeavers

  /** P: the PUBLIC length every local sampled histogram is padded to, ceil(beta * ceil(n / w)). */
  def paddedLength(beta: Double, n: Int, numWeavers: Int): Int = sampleSize(beta, (n + numWeavers - 1) / numWeavers)

  /** Scaled count of the Next-Fit: count / beta (Weave Sec. 3.4's 1/beta). */
  @inline def scaled(count: Int, beta: Double): Long = if (beta == 1.0) count.toLong else math.round(count / beta)

  // ===============================================================================================
  // 3.1a  Exactly s keys, uniformly without replacement (Knuth's selection sampling): key i is taken
  //       with probability (s - taken) / (n - i). The decision reads only the PRG and the two counters,
  //       never a key, and the write slot `taken` is a function of the PRG alone. The same formula and
  //       seed (GLOBAL_SEED ^ wIdx) as Weave's WeaveProtocolSampling (the order of a weaver's records after
  //       Step 1's shuffle is not fixed by Spark, so the two arms draw equally distributed, not equal, samples).
  // ===============================================================================================
  def sampleKeys(keys: Array[Int], s: Int, seed: Long): Array[Int] = {
    val n = keys.length
    require(s <= n, s"sample size $s exceeds the $n keys of this weaver")
    val out = new Array[Int](s)
    val takeAll = s == n
    val rand = new scala.util.Random(seed)
    var taken = 0
    var i = 0
    while (i < n) {
      if (takeAll || (n - i).toDouble * rand.nextDouble() < (s - taken)) {
        out(taken) = keys(i)
        taken += 1
      }
      i += 1
    }
    if (taken != s) throw new IllegalStateException(s"selection sampling took $taken keys, expected $s")
    out
  }

  // ===============================================================================================
  // 3.1b  Local sampled histogram, SAMPLING_METHOD = "sort+count": OSORT + count, no ReverseOCompact, padded
  //       to `padTo` entries. ("ohist_without_oalign", the default, is OHISTWithoutOALIGN.localHistogram.)
  //       The sample is sorted in place.
  // ===============================================================================================
  def localHistogram(sample: Array[Int], padTo: Int): Array[Long] = {
    val s = sample.length
    require(s <= padTo, s"sample of $s keys does not fit the public length $padTo")
    sortInts(sample)                                  // recursive bitonic: s_w is not a power of two
    val out = new Array[Long](padTo)
    var run = 0L
    var i = 0
    while (i < s) {
      val cur = sample(i)
      run += 1L
      // lastMask = -1 iff entry i ends its run. i == s - 1 is a PUBLIC index, so it is peeled.
      val lastMask: Int = if (i == s - 1) -1 else { val d = cur ^ sample(i + 1); (d | -d) >> 31 }
      out(i) = OALLOC.cMoveLong(lastMask & 1, DUMMY, pack(cur, run))
      run = run & ~lastMask.toLong                   // a new run starts after a run end
      i += 1
    }
    while (i < padTo) { out(i) = DUMMY; i += 1 }
    out
  }

  // 3.1b by SAMPLING_METHOD. Both methods sort the sample with sortInts (the recursive bitonic sort when
  // OSORT_ALGO = bitonic) and return P entries (key << 32 | count, dummies (Int.MaxValue, 0)) whose real
  // entries are the sample's distinct keys with their counts, so 3.2 cannot tell them apart.
  final val SORT_COUNT = "sort+count"
  final val OHIST_WITHOUT_OALIGN = "ohist_without_oalign"
  final val SAMPLING_METHODS = Seq(SORT_COUNT, OHIST_WITHOUT_OALIGN)

  /** The canonical SAMPLING_METHOD of a spelling ("" when empty, unchanged when unknown). */
  def canonicalMethod(raw: String): String = raw.trim.toLowerCase.replace(" ", "") match {
    case "sort+count" | "sortcount" | "sort_count" | "sort-count" => SORT_COUNT
    case "ohist_without_oalign" | "ohistwithoutoalign" | "ohist-without-oalign" => OHIST_WITHOUT_OALIGN
    case other => other
  }

  def localHistogram(sample: Array[Int], padTo: Int, method: String): Array[Long] = method match {
    case SORT_COUNT => localHistogram(sample, padTo)
    case OHIST_WITHOUT_OALIGN => OHISTWithoutOALIGN.localHistogram(sample, padTo, sortInts)
    case other => throw new IllegalArgumentException(
      s"SAMPLING_METHOD '$other' is not one of ${SAMPLING_METHODS.mkString(", ")}")
  }

  // ===============================================================================================
  // 3.2  Global sampled histogram from the concatenated local ones, in place: OSORT by key, count
  //      (the last entry of every run of equal keys carries the run's summed count, the others become
  //      dummies). The array keeps its length; the real entries stay in key order, dummies between them.
  // ===============================================================================================
  def globalHistogram(g: Array[Long]): Array[Long] = {
    val n = g.length
    if (n == 0) return g
    sortLongs(g)                                      // (key, count) order; dummies (Int.MaxValue, 0) last
    // The scan below turns every entry but the last of a run of equal keys into a dummy IN PLACE, so the real
    // entries stay in key order with dummies between them. Next-Fit and requireFits skip a dummy (count 0: it
    // neither adds load nor closes a reducer, and its key is never used), so the reducer boundaries are the same
    // as with the real entries compacted to the front; the former OCompact only moved them there.
    var run = 0L
    var prevKey = -1                                  // keys are >= 0, so entry 0 never continues a run
    var i = 0
    while (i < n) {
      val e = g(i)
      val k = keyOf(e)
      val dp = k ^ prevKey
      val samePrev = ~((dp | -dp) >> 31)              // -1 iff k == previous key
      run = countOf(e).toLong + (run & samePrev.toLong)
      val lastMask: Int = if (i == n - 1) -1 else { val d = k ^ keyOf(g(i + 1)); (d | -d) >> 31 }
      val dm = k ^ Int.MaxValue
      val realMask = (dm | -dm) >> 31                 // -1 iff k is not the dummy key
      val mark = lastMask & realMask
      g(i) = OALLOC.cMoveLong(mark & 1, DUMMY, pack(k, run))
      prevKey = k
      i += 1
    }
    g
  }

  /**
   * Next-Fit capacity of a sampled run. Every reducer still receives exactly n_r pairs (no DELTA, so all arrays
   * stay powers of two); the head-room for the sampling error is taken out of n_r instead, inside the per-pair
   * reserve OALLOC.nextFitCapacity already keeps for Step 1's shuffle deviation. A weaver's reals for a full
   * reducer exceed its quota n_r / w only if (shuffle deviation) + (its share of the sampling error) exceeds the
   * reserve, so the reserve is PAIR_SLACK_SIGMAS standard deviations of their sum:
   *   shuffle  : sigma_s^2 = n_r / w * (1 - 1/w)                              (OALLOC.nextFitCapacity)
   *   sampling : the samples in a key range of load L <= n_r are hypergeometric, so the estimate L-hat = count /
   *              beta has sd(L-hat - L) <= sqrt(n_r (1 - beta) / beta); one weaver carries 1/w of it.
   * Only public sizes enter (n_r, w, beta). With BETA = 1 this is OALLOC.nextFitCapacity.
   */
  def sampledCapacity(nr: Int, numWeavers: Int, beta: Double): Int = {
    val sigmaShuffle2 = nr.toDouble / numWeavers * (1.0 - 1.0 / numWeavers)
    val sigmaSample = math.sqrt(nr.toDouble * (1.0 - beta) / beta) / numWeavers
    nr - numWeavers * math.ceil(OALLOC.PAIR_SLACK_SIGMAS * math.sqrt(sigmaShuffle2 + sigmaSample * sigmaSample)).toInt
  }

  /** OALLOC.requireAlphaFits for a sampled run: h-hat's scaled counts must fit r reducers at `capacity`. */
  def requireFits(est: Array[Int], numReducers: Int, capacity: Int, alpha: Double): Unit = {
    val maxFreq = if (est.isEmpty) 0 else est.max
    if (maxFreq <= capacity && OALLOC.checkFit(est, numReducers, capacity)) return
    throw new IllegalArgumentException(
      s"ALPHA = $alpha is too small for this sampled input: the largest key is estimated at $maxFreq pairs, the Next-Fit " +
      s"capacity is $capacity (n_r minus the reserve for the shuffle deviation and the sampling error), and h-hat must " +
      s"fit $numReducers reducers. Raise ALPHA or BETA.")
  }

  /** Virtual last key of reducer j that Next-Fit never closes: above every real key. */
  @inline def virtualLastKey(numReducers: Int, j: Int): Int = Int.MaxValue - numReducers + j

  /** The scaled counts of h-hat as a dense array in h-hat's order (dummies 0), for OALLOC.requireAlphaFits. */
  def scaledCounts(g: Array[Long], beta: Double): Array[Int] = {
    val est = new Array[Int](g.length)
    var i = 0
    while (i < g.length) { est(i) = scaled(countOf(g(i)), beta).toInt; i += 1 }
    est
  }

  // ===============================================================================================
  // 3.3  Next-Fit over h-hat (real entries in key order, dummies between them), the same branchless scan as OALLOC.computeNextFit:
  //      capacity from OALLOC.nextFitCapacity, the condition of Weave's Algorithm 1, the safety cap on
  //      the last reducer. Returns last_key. Gaps between sampled keys stay on the current reducer.
  // ===============================================================================================
  def nextFit(g: Array[Long], beta: Double, numReducers: Int, capacity: Int): Array[Int] = {
    val r = numReducers
    val lastKey = Array.tabulate(r)(j => virtualLastKey(r, j))
    var cur = 0
    var load = 0L
    var i = 0
    while (i < g.length) {
      val e = g(i)
      val k = keyOf(e)
      val f = scaled(countOf(e), beta)                  // 0 for a dummy entry
      val fPos = ((f | -f) >>> 63).toInt
      // 1 iff load + f > capacity (and the entry is real): close the current reducer before k.
      val exceeds = ((((capacity.toLong - (load + f)) >>> 63) & 1L).toInt) & fPos
      // The last reducer is never closed: it takes everything that is left (the safety cap).
      val notLast = (cur - (r - 1)) >>> 31              // 1 iff cur < r - 1
      val closes = exceeds & notLast
      var j = 0
      while (j < r) {
        val d = j ^ cur
        val isCur = 1 - ((d | -d) >>> 31)
        lastKey(j) = OALLOC.cMove(isCur & closes, lastKey(j), k - 1)
        j += 1
      }
      cur += exceeds
      load = (load & (exceeds - 1).toLong) + f          // exceeds = 1 resets the load
      i += 1
    }
    lastKey
  }

  // ===============================================================================================
  // 3.4a  This weaver's real keys per reducer: key goes to the first reducer j with key <= last_key(j),
  //       the rule OALLOC's extraction uses. r branchless comparisons per key.
  // ===============================================================================================
  def realCountsPerReducer(keys: Array[Int], lastKey: Array[Int]): Array[Int] = {
    val r = lastKey.length
    val counts = new Array[Int](r)
    var i = 0
    while (i < keys.length) {
      val key = keys(i).toLong
      var found = 0
      var j = 0
      while (j < r) {
        val diff = key - lastKey(j).toLong - 1L
        val isLessEq = (diff >>> 63).toInt
        val m = isLessEq & (1 - found)
        counts(j) += m
        found |= m
        j += 1
      }
      i += 1
    }
    counts
  }
}
