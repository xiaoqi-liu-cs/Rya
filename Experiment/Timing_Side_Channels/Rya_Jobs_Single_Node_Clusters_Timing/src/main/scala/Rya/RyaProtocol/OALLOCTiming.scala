package Rya

import java.io.{File, PrintWriter}

/**
 * Implementation of Oblivious Balanced Allocation (OALLOC)
 * STRICTLY FOLLOWS RYA Algorithm
 * Timing build: New-Rya's OALLOC.scala (2026-10-31) with the per-worker sub-phase checkpoints of this build (BUILD/PACK,
 * SORT, SPLIT/SCAN of [1d]); no sampled path (the samplingEpsilon / sampledNrTilde / sampledNextFitCapacity helpers
 * are kept unchanged but unused).
 *
 * runOALLOC (SAMPLING=false), against paper Alg. 5:
 *   L1-14   [Phase 1] Next-Fit over the global histogram: last_key, and this weaver's RealCnt from its local histogram
 *           (L11; computeNextFitCapacity / computeNextFit). RealCnt[z] > C(lambda) aborts (L12-13, requireQuotaFits).
 *   L2      C(lambda) pairs per weaver-reducer pair (quotasFor).
 *   L15-18  [Phase 2] D_Arr[z] = C(lambda) - RealCnt[z] dummies with key LastKey[z].
 *   L19     [Phase 3] OSORT the reals and the dummies by key (a real sorts before a dummy of the same key).
 *   L20-24  [Phase 4] Partition z = the pairs with LastKey[z-1] < key <= LastKey[z]: exactly C(lambda) pairs.
 *   L25     Returns the partitions and RealCnt. The master sums the weavers' RealCnt (realCountsFromOALLOC) only when
 *           the reducer job needs real_counts before it starts (Global Median); it never runs Next-Fit itself.
 *
 * Options, read like BITONIC_VERSION on the driver and in every executor (RyaJobsClusters.ExecutorSideProps):
 *   OALLOC_SECURITY = "lambda"  (default) the paper's padding (Thm. 5.4, Alg. 5 L2): Next-Fit fills up to n_r (L8) and
 *                               every weaver sends C(lambda) = ceil(n_r/w + s(lambda)) pairs to every reducer,
 *                               s(lambda) = sqrt(4 lambda n_r / w) + 2 lambda. SAMPLING=true (Thm. 5.6, Sec. 5.4
 *                               Phase 3 (2)): the next-fit capacity becomes n_r + eps, so that each reducer receives
 *                               at most n_r~ = n_r + 2 eps real pairs (sampledNextFitCapacity), and
 *                               C~(lambda) = ceil(n_r~/w + s~(lambda)), s~ with n_r~ (samplingEpsilon). An overflow
 *                               aborts (Alg. 5 L12-13).
 *   OALLOC_SECURITY = "off"     the per-pair quotas split n_r exactly (pairQuota) and Next-Fit keeps the reserve
 *                               nextFitCapacity / SampledHistogram.sampledCapacity inside n_r.
 *   LAMBDA                      the statistical security parameter (default 20, failure probability 2^-LAMBDA).
 *
 * Step 1 (RyaProtocol, RyaProtocolSampling) sends every pair to the weaver an independent w-sided die picks (paper
 * Sec. 5, Phase 1), so n_w is Binomial(n, 1/w); newDiceSeed and dice below seed the dice.
 */
object OALLOC {

  // ======================================================================================================
  // [Options] OALLOC_SECURITY and LAMBDA
  // ======================================================================================================
  final val SECURITY_LAMBDA = "lambda"
  final val SECURITY_OFF = "off"
  final val SECURITIES = Seq(SECURITY_LAMBDA, SECURITY_OFF)

  private def prop(key: String, default: String): String = {
    val v = sys.props.getOrElse(key, default)
    if (v == null || v.trim.isEmpty) default else v.trim.toLowerCase
  }

  // -DOALLOC_SECURITY=lambda|off and -DLAMBDA, read like BITONIC_VERSION; empty means the default.
  def security: String = prop("OALLOC_SECURITY", SECURITY_LAMBDA)
  def lambdaOn: Boolean = security == SECURITY_LAMBDA
  def lambda: Double = prop("LAMBDA", "20").toDouble

  /** Rejects a misspelled OALLOC_SECURITY or a non-positive LAMBDA before the run starts (RyaConfig). */
  def requireValidOptions(): Unit = {
    require(SECURITIES.contains(security), s"OALLOC_SECURITY must be ${SECURITIES.mkString(" or ")}, got '$security'")
    require(lambda > 0, s"LAMBDA must be positive, got $lambda")
  }

  /** The LAMBDA column of result.csv: the value with OALLOC_SECURITY=lambda, empty with "off". */
  def lambdaLabel: String = if (lambdaOn) f"$lambda%.0f" else ""

  // ======================================================================================================
  // [Step 1 routing] The die of mapper m is a PRG seeded from one driver-side SecureRandom seed per run, so a
  // recomputed partition (Spark lineage) rolls the same dice while two runs differ.
  // ======================================================================================================
  def newDiceSeed(): Long = new java.security.SecureRandom().nextLong()
  def dice(seed: Long, mapperIdx: Int): java.util.SplittableRandom =
    new java.util.SplittableRandom(seed ^ (mapperIdx.toLong * 0x9E3779B97F4A7C15L))

  // ======================================================================================================
  // [Security parameter] OALLOC_SECURITY=lambda
  // ======================================================================================================
  /** s(lambda) = sqrt(4 lambda m) + 2 lambda for a per-pair mean m = n_r / w (Thm. 5.4). */
  def sLambda(meanPerPair: Double, lam: Double): Double = math.sqrt(4.0 * lam * meanPerPair) + 2.0 * lam

  /** C(lambda) = ceil(n_r / w + s(lambda)) (Alg. 5 L2). */
  def pairQuotaLambda(nr: Long, numWeavers: Int, lam: Double): Int = {
    val m = nr.toDouble / numWeavers
    math.ceil(m + sLambda(m, lam)).toInt
  }

  /**
   * eps of Thm. 5.6, eps in O(sqrt(n (lambda + log n) / beta)) (beta inside the square root). Every pair is sampled
   * with probability beta (paper Sec. 5.4 Phase 2 (1)), so a key range whose true count is T is estimated as S = X / beta,
   * X ~ Bin(T, beta). Chernoff: P[|S - T| >= eps] <= 2 exp(-beta eps^2 / (3T)); a union bound over the O(n^2) key ranges
   * at failure probability 2^-lambda needs beta eps^2 / (3T) >= lambda ln 2 + ln 2 + 2 ln n. The ranges that matter
   * have T below n_r + 2 eps (a key: at most n_r pairs; a reducer: estimated at most n_r + eps, see
   * sampledNextFitCapacity), and for them the condition at T = n_r + eps suffices: the tail that overloads a reducer is
   * the lower one, whose constant is 2 instead of 3, which covers T up to n_r + 2 eps as long as eps <= n_r. Solved by
   * fixed-point iteration; n_r <= n keeps eps within the O(.) of Thm. 5.6.
   */
  def samplingEpsilon(nr: Long, n: Long, beta: Double, lam: Double): Double = {
    val L = lam * math.log(2.0) + math.log(2.0) + 2.0 * math.log(n.toDouble)
    var eps = 0.0
    var it = 0
    while (it < 20) { eps = math.sqrt(3.0 * (nr + eps) * L / beta); it += 1 }
    eps
  }

  /** n_r~ = n_r + 2 eps (Thm. 5.6). */
  def sampledNrTilde(nr: Long, n: Long, beta: Double, lam: Double): Long =
    nr + math.ceil(2.0 * samplingEpsilon(nr, n, beta, lam)).toLong

  /**
   * Next-Fit capacity of a sampled run with OALLOC_SECURITY=lambda (paper Sec. 5.4 Phase 3 (2), Thm. 5.6):
   *   i) the next-fit capacity becomes n_r + eps, so that each reducer receives at most n_r~ = n_r + 2 eps real pairs.
   * Next-Fit packs the estimated histogram h-hat (the scaled sample counts). With probability at least 1 - 2^-lambda
   * every key range's estimate S lies within eps of its true count T (samplingEpsilon), and then
   *   - every key fits into one reducer: a key has at most alpha * n / r = n_r pairs (Thm. 5.3), so its estimate is
   *     below n_r + eps, the capacity;
   *   - every reducer receives at most n_r~ real pairs: Next-Fit fills it up to an estimated n_r + eps, so its true
   *     load is below n_r + 2 eps = n_r~, the load C~(lambda) = n_r~/w + s~(lambda) is computed for (Thm. 5.4 with
   *     n_r~ in place of n_r: each weaver holds Bin(T, 1/w) of it, T <= n_r~).
   * So one eps of n_r~ is for the estimate of the largest key and the other for the estimation error of a full
   * reducer. Next-Fit at capacity n_r~ itself would let a reducer's true load reach n_r~ + eps, which C~(lambda) does
   * not cover (about 5% aborts per run at w = 8, beta = 0.01, lambda = 20); at capacity n_r it would reject a key whose
   * estimate exceeds n_r although Thm. 5.6 admits it. The capacity costs no communication: every weaver sends
   * C~(lambda) pairs to every reducer whatever the capacity. floor(eps) keeps the capacity at most n_r + eps.
   */
  def sampledNextFitCapacity(nr: Long, n: Long, beta: Double, lam: Double): Long =
    nr + math.floor(samplingEpsilon(nr, n, beta, lam)).toLong

  /** The per-pair quotas of weaver wIdx: C(lambda) for every reducer, or pairQuota (OALLOC_SECURITY=off). */
  def quotasFor(nr: Int, pairQuotaLam: Int, numReducers: Int, numWeavers: Int, wIdx: Int): Array[Int] =
    if (lambdaOn) Array.fill(numReducers)(pairQuotaLam)
    else Array.tabulate(numReducers)(j => pairQuota(nr, numWeavers, wIdx, j))

  // ======================================================================================================
  // [real_counts for the master] SAMPLING=false: every weaver's OALLOC adds (wIdx, its RealCnt from Next-Fit) to an
  // accumulator. The master needs the per-reducer totals before the reducers start only for Global Median (to locate
  // the median); only then does it run OALLOC's map stage first (RyaMapStage: the reducer job reuses that shuffle
  // output, OALLOC runs once). Every other job stays one lazy job. The totals are the weavers' counts, as in Alg. 5
  // ("returns real_counts along with partitions"). (SAMPLING=true: the weavers count RealCnt in the plan stage of
  // RyaProtocolSampling, whose result reaches the master before OALLOC runs.)
  // ======================================================================================================
  def needsRealCountsEarly(jobType: String): Boolean = jobType.trim.toLowerCase == "globalmedian"

  /** The per-reducer totals of the weavers' RealCnt in acc, keyed by weaver (a recomputed task cannot count twice);
    * null unless all numWeavers weavers reported. Every job other than Global Median reads them after the timed run,
    * for the per-worker report (REALS_OWNED). */
  def sumRealCounts(
      acc: org.apache.spark.util.CollectionAccumulator[(Int, Array[Int])],
      numWeavers: Int,
      numReducers: Int
  ): Array[Int] = {
    import scala.collection.JavaConverters._
    val byWeaver = acc.value.asScala.groupBy(_._1).map { case (w, xs) => (w, xs.head._2) }
    if (byWeaver.size != numWeavers) return null
    val total = new Array[Int](numReducers)
    for ((_, c) <- byWeaver; j <- 0 until numReducers) total(j) += c(j)
    total
  }

  def realCountsFromOALLOC(
      sc: org.apache.spark.SparkContext,
      toReducers: org.apache.spark.rdd.RDD[(Int, (Int, Array[Byte]))],
      acc: org.apache.spark.util.CollectionAccumulator[(Int, Array[Int])],
      numWeavers: Int,
      numReducers: Int
  ): Array[Int] = {
    val dep = toReducers.dependencies.head
      .asInstanceOf[org.apache.spark.ShuffleDependency[Int, (Int, Array[Byte]), (Int, Array[Byte])]]
    val start = System.nanoTime()
    org.apache.spark.RyaMapStage.run(sc, dep)
    val total = sumRealCounts(acc, numWeavers, numReducers)
    if (total == null)
      throw new IllegalStateException(s"OALLOC returned the real_counts of fewer than $numWeavers weavers")
    println(f"      [OALLOC] map stage run first for real_counts (${(System.nanoTime() - start) / 1e9}%.3f s): " +
            total.mkString("[", ", ", "]"))
    total
  }

  // ======================================================================================================
  def runOALLOC(
      // Replaced `inKeys` and `inRecords` with a direct Iterator to avoid Memory Bloat
      // (key, FixedLengthText bytes): the weaver never holds a record as Array[String]
      iter: Iterator[(Int, Array[Byte])],
      localHistogram: Array[Int],
      globalHistogram: Array[Int],
      numReducers: Int,
      numWeavers: Int,
      alpha: Double,
      numFields: Int,
      recordBytes: Int,   // PUBLIC record length; the shared dummy is encoded to exactly this size
      nGlobalTotal: Int,
      wIdx: Int,  // Current Weaver ID
      // Time spent pulling this weaver's records out of the shuffle reader, reported separately
      // from the algorithm's own CPU. null disables the measurement.
      dbgIn: org.apache.spark.util.LongAccumulator = null,
      // The same nanoseconds as dbgIn, charged to the worker that spent them.
      dbgInPw: PerWorkerAcc = null,
      dbgInThreadCpuPw: PerWorkerAcc = null,
      // [1d] sub-phases: BUILD/PACK = Next-Fit, the quotas, reading the reals (without the pulls) and the dummies;
      // SORT = OSORT of the reals and the dummies; SPLIT/SCAN = the partition by key range.
      dbgBuildNonPullPw: PerWorkerAcc = null,
      dbgSortPw: PerWorkerAcc = null,
      dbgSplitPw: PerWorkerAcc = null
  ): (Array[(Array[Int], Array[Array[Byte]])], Array[Int]) = {

    val buildStart = System.nanoTime()

    val nr_global = math.ceil(alpha * nGlobalTotal / numReducers).toInt

    // ===========================================================================================
    // [OALLOC Phase 1] (Alg. 5 L1-14) Next-Fit over the global histogram: last_key, and this weaver's real_counts
    // (RealCnt, from its local histogram, L11). OALLOC_SECURITY=lambda fills every reducer up to n_r (L8);
    // OALLOC_SECURITY=off keeps the per-pair reserve inside n_r (nextFitCapacity).
    val (last_key, real_counts) =
      if (lambdaOn) computeNextFitCapacity(localHistogram, globalHistogram, numReducers, nr_global)
      else computeNextFit(localHistogram, globalHistogram, numReducers, numWeavers, nr_global)

    // ===========================================================================================
    // [OALLOC Phase 2] (Alg. 5 L2, L15-18) Pad every weaver -> reducer pair to a PUBLIC quota.
    // This weaver sends exactly quotas(j) pairs to reducer j, real or dummy, so the traffic matrix depends only on
    // (N, alpha, r, w, lambda). OALLOC_SECURITY=lambda: quotas(j) = C(lambda) for every reducer (Thm. 5.4).
    // OALLOC_SECURITY=off: quotas(j) = pairQuota(w, j); summed over the weavers a reducer still receives nr_global
    // pairs, and summed over the reducers this weaver still holds exactly C_tot / w, so the total stays alpha * N.
    // D_Arr[j] = quotas(j) - RealCnt[j] dummies with key last_key(j); RealCnt[j] > quotas(j) aborts (Alg. 5 L12-13).
    val quotas = quotasFor(nr_global, pairQuotaLambda(nr_global, numWeavers, lambda), numReducers, numWeavers, wIdx)
    val gen_dummies = Array.tabulate(numReducers)(j => quotas(j) - real_counts(j))
    requireQuotaFits(gen_dummies, quotas, wIdx)

    // Allocate exact memory (SoA)
    val N_total = quotas.sum
    var L_w_meta = new Array[Long](N_total)
    var L_w_records = new Array[Array[Byte]](N_total)

    // Populate real items directly from Spark Iterator into OSORT Arrays
    var i = 0
    // Timing boundary: TimedIO.pull charges the pull only; the loop below counts as phase CPU.
    val iterTimed = TimedIO.pull(iter, dbgIn, null, dbgInPw, null, dbgInThreadCpuPw)
    while (iterTimed.hasNext) {
        val tuple = iterTimed.next()
        val key = tuple._1
        val record = tuple._2
        // Pack Real items: Key in high 32 bits, isDummy (0L) in bit 31
        L_w_meta(i) = (key.toLong << 32) | (0L << 31)
        L_w_records(i) = record
        i += 1
    }

    // `i` is exactly `my_n` after the Iterator loop
    var writeIdx = i
    for (j <- 0 until numReducers) {
        val dKey = last_key(j).toLong
        for (_ <- 0 until gen_dummies(j)) {
            // Pack Dummy items: Key in high 32 bits, isDummy (1L) in bit 31
            L_w_meta(writeIdx) = (dKey << 32) | (1L << 31)
            L_w_records(writeIdx) = FixedLengthText.filler(numFields, recordBytes)
            writeIdx += 1
        }
    }
    val buildEnd = System.nanoTime()

    // ===========================================================================================
    // [OALLOC Phase 3] OSORT by Key (Handles Reals + Dummies with keys \in last_key)
    // L_w := OSORT(L_w) /* by keys */
    OSORT_Record.runOSORT(L_w_meta, L_w_records)
    val sortEnd = System.nanoTime()

    // ======================================================================================================
    // [OALLOC Phase 4] Extracting Final Partitions & Distribute to Reducers  (Two-Pass Fixed Array - NO ArrayBuffer)
    // Scan L_w and add i-th key-value pair to Part_j if L_w[i].tag == j
    // STEP 1: Branchless counting to define exact precise sizes
    val counts = new Array[Int](numReducers)
    for (i <- 0 until N_total) {
        // Unpack the tag to get key
        val key = (L_w_meta(i) >>> 32).toInt
        var found = 0

        for (r <- 0 until numReducers) {
            // Strictly branchless bitwise logic
            val diff = key.toLong - last_key(r).toLong - 1L
            val isLessEq = (diff >>> 63).toInt // If diff < 0, then it is 1.

            val matchR = isLessEq & (1 - found)
            counts(r) += matchR
            found |= matchR
        }
    }

    val finalPartitions = new Array[(Array[Int], Array[Array[Byte]])](numReducers)
    var currentOffset = 0
    // STEP 2: Strict Sequential allocation
    for (r <- 0 until numReducers) {
        val size = counts(r)
        val pKeys = new Array[Int](size)
        val pRecords = new Array[Array[Byte]](size)

        // Since OSORT perfectly clustered the elements and boundary sizes are public (computed obliviously),
        // we extract the partitions using deterministic block copy. Zero instruction branch leakage.
        // Unpack from Meta during partition extraction
        for (i <- 0 until size) {
            val srcIdx = currentOffset + i
            val meta = L_w_meta(srcIdx)

            val k = (meta >>> 32).toInt
            val isDummy = ((meta >>> 31) & 1L).toInt
            // if isDummy == 1, dummyMask = 0xFFFFFFFF; if 0, dummyMask = 0x00000000
            val dummyMask = -isDummy

            // Branchless CMOV. Use Int.MaxValue as Key to represent Dummy element
            pKeys(i) = (Int.MaxValue & dummyMask) | (k & ~dummyMask)
        }
        // Native memory copy instead of iterating element by element
        System.arraycopy(L_w_records, currentOffset, pRecords, 0, size)

        finalPartitions(r) = (pKeys, pRecords)
        currentOffset += size
    }

    val splitEnd = System.nanoTime()
    // The iterator's pull time was already charged to OALLOC_IN. Keep it out of the build detail.
    if (dbgBuildNonPullPw != null) dbgBuildNonPullPw.addHere(math.max(0L, buildEnd - buildStart - iterTimed.nanos))
    if (dbgSortPw != null) dbgSortPw.addHere(sortEnd - buildEnd)
    if (dbgSplitPw != null) dbgSplitPw.addHere(splitEnd - sortEnd)

    // Free Memory
    L_w_meta = null; L_w_records = null

    // return Part_1...Part_r and RealCnt (Alg. 5 L25)
    (finalPartitions, real_counts)
  }


  // ======================================================================================================
  // --- Oblivious CMOV (Conditional Move) ---
  // If cond == 1, returns b, else returns a. Done without 'if' in logic.
  @inline def cMove(cond: Int, a: Int, b: Int): Int = {
    val mask = -cond // if 1 => 0xFFFFFFFF, if 0 => 0x00000000
    (a & ~mask) | (b & mask)
  }

  // --- Oblivious CMOV for Long Type ---
  @inline def cMoveLong(cond: Int, a: Long, b: Long): Long = {
    val mask = -(cond.toLong) // if 1 => 0xFFFFFFFFFFFFFFFFL, if 0 => 0x0000000000000000L
    (a & ~mask) | (b & mask)
  }


  // ======================================================================================================
  // [Alpha Feasibility Check]
  // Purely a usability guard around the Next-Fit configuration; it is NOT part
  // of the Rya algorithm and does nothing when alpha is already large enough.
  // ======================================================================================================

  // Does Next-Fit keep every key within numReducers bins at this capacity?
  def checkFit(globalHistogram: Array[Int], numReducers: Int, capacity: Int): Boolean = {
    var binsUsed = 0
    var currentBinLoad = 0
    var i = 0
    while (i < globalHistogram.length) {
      val freq = globalHistogram(i)
      if (freq > 0) {
        if (currentBinLoad + freq > capacity) {
          binsUsed += 1
          currentBinLoad = freq
        } else {
          currentBinLoad += freq
        }
      }
      i += 1
    }
    binsUsed < numReducers
  }

  // Smallest n_r that satisfies both conditions, used only to recommend an alpha.
  def minFeasibleNr(globalHistogram: Array[Int], numReducers: Int): Int = {
    val maxFreq = globalHistogram.max
    var lo = math.max(1, maxFreq)
    var hi = math.max(lo, globalHistogram.sum)
    while (lo < hi) {
      val mid = lo + (hi - lo) / 2
      if (checkFit(globalHistogram, numReducers, mid)) hi = mid else lo = mid + 1
    }
    lo
  }

  // Abort with an actionable message when the configured alpha is too small.
  def requireAlphaFits(globalHistogram: Array[Int], numReducers: Int, numWeavers: Int, nr_global: Int): Unit = {
    val n_global = globalHistogram.sum
    if (n_global <= 0 || globalHistogram.isEmpty) return

    val maxFreq = globalHistogram.max
    val capacity = nextFitCapacity(nr_global, numWeavers)
    if (capacity >= maxFreq && checkFit(globalHistogram, numReducers, capacity)) return

    // Smallest n_r whose Next-Fit capacity (n_r minus the per-pair reserve) is large enough.
    val neededCapacity = minFeasibleNr(globalHistogram, numReducers)
    var neededNr = neededCapacity
    while (nextFitCapacity(neededNr, numWeavers) < neededCapacity) neededNr += neededCapacity - nextFitCapacity(neededNr, numWeavers)
    val currentAlpha = (nr_global.toDouble * numReducers) / n_global
    val neededAlpha = (neededNr.toDouble * numReducers) / n_global
    // Round the recommendation UP to 2 decimals so pasting it back is guaranteed
    // to clear the bar rather than land just under it.
    val recommended = math.ceil(neededAlpha * 100.0) / 100.0

    val reason =
      if (capacity < maxFreq)
        f"the most frequent key has $maxFreq values, which alone exceeds the Next-Fit capacity $capacity"
      else
        f"Next-Fit needs more than numReducers = $numReducers bins at capacity $capacity"

    throw new IllegalArgumentException(
      f"%n" +
      f"      ============================================================%n" +
      f"      [ERROR] ALPHA is too small for this input.%n" +
      f"      ============================================================%n" +
      f"        Reason        : $reason.%n" +
      f"        n             : $n_global%n" +
      f"        numReducers   : $numReducers%n" +
      f"        max h(k)      : $maxFreq%n" +
      f"        current ALPHA : $currentAlpha%.4f   ->  n_r = $nr_global, Next-Fit capacity = $capacity%n" +
      f"        minimum ALPHA : $neededAlpha%.4f   ->  n_r = $neededNr, Next-Fit capacity = $neededCapacity%n" +
      f"%n" +
      f"        Set ALPHA to at least $recommended%.2f in run_Rya_Jobs.sh (or -DALPHA)%n" +
      f"        and re-run.%n" +
      f"      ============================================================")
  }

  // OALLOC_SECURITY=lambda: Next-Fit packs up to n_r itself (Alg. 5 L8), so the guard checks capacity n_r.
  def requireFitsCapacity(globalHistogram: Array[Int], numReducers: Int, capacity: Int): Unit = {
    if (globalHistogram.isEmpty || globalHistogram.sum <= 0) return
    val maxFreq = globalHistogram.max
    if (maxFreq <= capacity && checkFit(globalHistogram, numReducers, capacity)) return
    throw new IllegalArgumentException(
      s"ALPHA is too small for this input: Next-Fit at capacity n_r = $capacity (OALLOC_SECURITY=lambda) " +
      s"needs more than $numReducers reducers, or the largest key ($maxFreq pairs) exceeds n_r. Raise ALPHA.")
  }

  // ======================================================================================================
  // [Per-Pair Padding] Everything here depends only on PUBLIC sizes (n_r, numWeavers, w, j).
  // ======================================================================================================

  // OALLOC_SECURITY=off: how many pairs weaver w sends to reducer j: floor(n_r / w), plus 1 for the (n_r mod w)
  // weavers in a cyclic window that starts at j * (n_r mod w). The windows of consecutive reducers tile the weavers in
  // order, so each reducer's quotas sum to n_r, and each weaver's quotas sum to exactly its share of
  // C_tot = r * n_r (C_tot / w, plus 1 for the first C_tot mod w weavers).
  def pairQuota(nr: Int, numWeavers: Int, w: Int, j: Int): Int = {
    val extra = nr % numWeavers
    nr / numWeavers + (if (Math.floorMod(w - j * extra, numWeavers) < extra) 1 else 0)
  }

  // OALLOC_SECURITY=off: Next-Fit fills a reducer with real pairs only up to this capacity, so that no weaver's share
  // of a reducer's reals exceeds its quota. Step 1 deals the pairs out with independent dice, so a weaver's share of
  // a reducer's L reals deviates from L / w by about sqrt(L/w * (1 - 1/w)) <= sqrt(n_r/w * (1 - 1/w)).
  // PAIR_SLACK_SIGMAS of these deviations are reserved on every pair.
  val PAIR_SLACK_SIGMAS = 6.0
  def nextFitCapacity(nr: Int, numWeavers: Int): Int = {
    val sigma = math.sqrt(nr.toDouble / numWeavers * (1.0 - 1.0 / numWeavers))
    nr - numWeavers * math.ceil(PAIR_SLACK_SIGMAS * sigma).toInt
  }

  // A weaver holding more reals for a reducer than its quota cannot pad that pair down to the quota (Alg. 5 L12-13).
  // It takes a deviation beyond s(lambda) (or the reserve above), so this only guards against pathological inputs.
  def requireQuotaFits(gen_dummies: Array[Int], quotas: Array[Int], wIdx: Int): Unit = {
    val j = gen_dummies.indexWhere(_ < 0)
    if (j >= 0) throw new IllegalStateException(
      s"weaver $wIdx holds ${quotas(j) - gen_dummies(j)} real pairs for reducer $j, more than its quota of " +
      s"${quotas(j)}. " + (if (lambdaOn) "Raise LAMBDA (or ALPHA)" else "Raise PAIR_SLACK_SIGMAS in OALLOC.scala (or ALPHA)") +
      " and re-run.")
  }

  // ======================================================================================================
  // [Next Fit Strategy Calculation] OALLOC_SECURITY=off, capacity nextFitCapacity(n_r, w)
  // Returns last_key (the largest key of every reducer) and real_counts (THIS weaver's reals per reducer).
  def computeNextFit(
      localHistogram: Array[Int],
      globalHistogram: Array[Int],
      numReducers: Int,
      numWeavers: Int,
      nr_global: Int
  ): (Array[Int], Array[Int]) = {
    // ======================================================================================================
    // Check whether the configured alpha works for this input. If it does not,
    // stop and tell the user which alpha to use, instead of silently raising
    // nr_global behind their back: the run would then no longer be the run they
    // asked for, and its numbers are not comparable to any other.
    requireAlphaFits(globalHistogram, numReducers, numWeavers, nr_global)

    // Next-Fit packs real pairs up to the capacity left after the per-pair reserve.
    nextFitScan(localHistogram, globalHistogram, numReducers, nextFitCapacity(nr_global, numWeavers))
  }

  // [Next Fit Strategy Calculation] OALLOC_SECURITY=lambda, capacity n_r (Alg. 5 L8).
  def computeNextFitCapacity(
      localHistogram: Array[Int],
      globalHistogram: Array[Int],
      numReducers: Int,
      capacity: Int
  ): (Array[Int], Array[Int]) = {
    requireFitsCapacity(globalHistogram, numReducers, capacity)
    nextFitScan(localHistogram, globalHistogram, numReducers, capacity)
  }

  // [Alg. 5 L1-14] The branchless Next-Fit scan at a given capacity.
  private def nextFitScan(
      localHistogram: Array[Int],
      globalHistogram: Array[Int],
      numReducers: Int,
      adjustedNrGlobal: Int
  ): (Array[Int], Array[Int]) = {
    // ======================================================================================================
    // Start Next-Fit
    val k_len = globalHistogram.length

    // We initialize first_key as `k_len + j`. If a reducer gets NO real keys,
    // its dummies will use this virtual key, mapping flawlessly into the extended R_Arr!
    val last_key = Array.tabulate(numReducers)(j => k_len + j)
    val real_counts = Array.fill(numReducers)(0) // Stores Local Counts

    var currentReducer = 0
    var currentLoad = 0

    // Forward Linear Scan (O(k) strictly oblivious)
    for (i <- 0 until k_len) {
        val freq_global = globalHistogram(i)
        val freq_local = localHistogram(i)

        // Weave Algorithm 1 condition: while kv_real[j] + h[k] <= kv_tot
        val spaceDiff = adjustedNrGlobal - (currentLoad + freq_global)
        val freqIsPositive = ((freq_global | -freq_global) >>> 31).toInt
        // If spaceDiff < 0 (meaning currentLoad + freq_global > adjustedNrGlobal), the sign bit will be 1
        val exceeds = ((spaceDiff >>> 31) & 1) & freqIsPositive

        // Obliviously jump to next reducer and reset its load
        currentReducer = cMove(exceeds, currentReducer, currentReducer + 1)
        currentLoad = cMove(exceeds, currentLoad, 0)

        // Safety Cap: if alpha is too small, dump remaining items to the last reducer
        // to prevent OutOfBounds Exceptions when writing to C_global
        val capDiff = numReducers - 1 - currentReducer
        val isCapped = ((capDiff >>> 31) & 1)
        val cappedReducer = cMove(isCapped, currentReducer, numReducers - 1)

        // Overwritte only if the Key exists
        last_key(cappedReducer) = cMove(freqIsPositive, last_key(cappedReducer), i)

        currentLoad += freq_global

        // Oblivious array update using bitwise masks
        for (j <- 0 until numReducers) {
            val diffJ = j ^ cappedReducer
            val isTarget = 1 - ((diffJ | -diffJ) >>> 31).toInt
            // This weaver's reals for reducer j
            real_counts(j) += isTarget * freq_local
        }
    }

    (last_key, real_counts)
  }
  // ======================================================================================================
}
