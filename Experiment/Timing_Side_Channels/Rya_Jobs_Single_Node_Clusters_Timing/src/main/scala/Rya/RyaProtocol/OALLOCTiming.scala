package Rya

/**
 * Implementation of Oblivious Balanced Allocation (OALLOC): paper Alg. 5. Timing build: Final-Rya's OALLOC.scala (2026-10-28)
 * with the per-worker sub-phase checkpoints of this build (BUILD/PACK, SORT, SPLIT/SCAN of [1d]); no sampled path.
 *
 * runOALLOC, against Alg. 5:
 *   L1-14   Next-Fit over the global histogram: last_key, and this weaver's RealCnt (Next-Fit's own; returned with the
 *           partitions for the master, never recounted). L12-13: RealCnt[z] > C(lambda) aborts.
 *   L15     OSORT the n_w reals by key.
 *   L16-23  D_Arr[z] = C(lambda) - RealCnt[z]. After the sort the reals of R_z are the positions [P_z, P_z + RealCnt[z]),
 *           P_z = RealCnt[1] + ... + RealCnt[z-1], and each moves by expf = D_Arr[1] + ... + D_Arr[z-1] (L19-20, L23).
 *           One pass over the n_w positions with an active-block pointer that advances at most once per position
 *           (the reducers without a real of this weaver are skipped beforehand). The other slots are the keyless
 *           dummies (L21-22), a fresh FixedLengthText.filler each; the code fills all r * C(lambda) - n_w of them in one
 *           loop of public length instead of D_Arr[z] per reducer (same list, no data-dependent loop count).
 *   L24     ReverseORCOMPACT_Record moves every real to i + expf[i].
 *   L25-26  Partition z = the C(lambda) slots of block z, by position.
 *
 * Options, read like BITONIC_VERSION on the driver and in every executor (RyaJobs.prepareClusterExecutors):
 *   OALLOC_SECURITY = "lambda"  (default) the paper's padding (Thm. 5.4, Alg. 5 L2): Next-Fit fills up to n_r and every
 *                               weaver sends C(lambda) = ceil(n_r/w + s(lambda)) pairs to every reducer,
 *                               s(lambda) = sqrt(4 lambda n_r / w) + 2 lambda. An overflow aborts (Alg. 5 L12-13).
 *   OALLOC_SECURITY = "off"     the per-pair quotas split n_r exactly (pairQuota) and Next-Fit keeps the reserve
 *                               nextFitCapacity inside n_r.
 *   LAMBDA                      the statistical security parameter (default 20, failure probability 2^-LAMBDA).
 *
 * Step 1 (RyaProtocol) sends every pair to the weaver an independent w-sided die picks (paper
 * Sec. 5.1), so n_w is Binomial(n, 1/w); newDiceSeed and dice below seed the dice.
 *
 * Oblivious: the OSORT depends on n_w, the reverse compaction on N_total, the slot fill and the cut on the public
 * quotas; every position of the pass does the same constant work. The pass indexes two O(r) arrays by a secret
 * pointer: as the paper's Next-Fit (Alg. 5 L6-14) and computeNextFit (last_key(cappedReducer)), it relies on O(r)
 * arrays (LastKey, RealCnt) living in trusted memory. No loop runs a data-dependent number of times.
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

  /** The per-pair quotas of weaver wIdx: C(lambda) for every reducer, or pairQuota (OALLOC_SECURITY=off). */
  def quotasFor(nr: Int, pairQuotaLam: Int, numReducers: Int, numWeavers: Int, wIdx: Int): Array[Int] =
    if (lambdaOn) Array.fill(numReducers)(pairQuotaLam)
    else Array.tabulate(numReducers)(j => pairQuota(nr, numWeavers, wIdx, j))

  // ======================================================================================================
  // [real_counts for the master] Every weaver's OALLOC adds (wIdx, its RealCnt) to an accumulator. The master needs
  // the per-reducer totals before the reducers start only for Global Median (to locate the median); then it runs
  // OALLOC's map stage first (RyaMapStage: the reducer job reuses that shuffle output, OALLOC runs once). Every other
  // job stays one lazy job, and the per-worker report (REALS_OWNED) sums the accumulator after the timed run
  // (sumRealCounts). The totals are the weavers' counts, as in Alg. 5 ("returns RealCnt along with the partitions").
  // ======================================================================================================
  def needsRealCountsEarly(jobType: String): Boolean = jobType.trim.toLowerCase == "globalmedian"

  /** The per-reducer totals of the weavers' RealCnt in acc, keyed by weaver (a recomputed task cannot count twice);
    * null unless all numWeavers weavers reported. */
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
      recordBytes: Int,   // PUBLIC record length; every dummy is encoded to exactly this size
      nGlobalTotal: Int,
      wIdx: Int,  // Current Weaver ID
      // Time spent pulling this weaver's records out of the shuffle reader, reported separately
      // from the algorithm's own CPU. null disables the measurement.
      dbgIn: org.apache.spark.util.LongAccumulator = null,
      // The same nanoseconds as dbgIn, charged to the worker that spent them.
      dbgInPw: PerWorkerAcc = null,
      dbgInThreadCpuPw: PerWorkerAcc = null,
      // [1d] sub-phases: BUILD/PACK = Next-Fit, reading the reals (without the pulls), the destinations and the
      // dummies; SORT = OSORT of the n_w reals + the reverse compaction; SPLIT/SCAN = the cut into partitions.
      dbgBuildNonPullPw: PerWorkerAcc = null,
      dbgSortPw: PerWorkerAcc = null,
      dbgSplitPw: PerWorkerAcc = null
  ): (Array[(Array[Int], Array[Array[Byte]])], Array[Int]) = {

    val buildStart = System.nanoTime()

    val nr_global = math.ceil(alpha * nGlobalTotal / numReducers).toInt

    // ===========================================================================================
    // [Alg. 5 L1-14] Next-Fit over the global histogram: last_key, and this weaver's RealCnt (its n_w reals in all).
    val (last_key, real_counts) =
      if (lambdaOn) computeNextFitCapacity(localHistogram, globalHistogram, numReducers, nr_global)
      else computeNextFit(localHistogram, globalHistogram, numReducers, numWeavers, nr_global)

    // ===========================================================================================
    // [Alg. 5 L2, L18] Public per-pair quotas, D_Arr[z] = quota(z) - RealCnt[z]; RealCnt > quota aborts (L12-13).
    // This weaver sends exactly quota(z) pairs to reducer z, real or dummy, so the traffic matrix depends only on
    // (n, alpha, r, w, lambda).
    val quotas = quotasFor(nr_global, pairQuotaLambda(nr_global, numWeavers, lambda), numReducers, numWeavers, wIdx)
    val d_Arr = Array.tabulate(numReducers)(z => quotas(z) - real_counts(z))
    requireQuotaFits(d_Arr, quotas, wIdx)
    val nw = real_counts.sum

    // ===========================================================================================
    // [Alg. 5 L15] OSORT the n_w reals by key.
    val (sMeta, sRecords, pullNanos) = readReals(iter, nw, wIdx, dbgIn, dbgInPw, dbgInThreadCpuPw)
    val sortStart = System.nanoTime()
    OSORT_Record.runOSORT(sMeta, sRecords)
    val sortEnd = System.nanoTime()

    // ===========================================================================================
    // [Alg. 5 L16-23] expf from RealCnt alone, no key is looked at. After the sort the reals of R_z are the positions
    // [P_z, P_z + RealCnt[z]), P_z = RealCnt[0] + ... + RealCnt[z-1], and each moves by expf = D_Arr[0] + ... +
    // D_Arr[z-1]. The blocks of the reducers that hold a real of this weaver are listed first (trusted memory, O(r)):
    // blockEnd = where the block ends, blockShift = its expf. A reducer without a real only adds its D_Arr to the
    // shift of the next listed block, so the pointer below advances at most once per position.
    val blockEnd = new Array[Int](numReducers)
    val blockShift = new Array[Int](numReducers)
    var b = 0
    var end = 0
    var shiftAcc = 0
    var z = 0
    while (z < numReducers) {
        end += real_counts(z)
        blockEnd(b) = end
        blockShift(b) = shiftAcc
        b += (-real_counts(z)) >>> 31   // keep the entry iff RealCnt[z] > 0
        shiftAcc += d_Arr(z)
        z += 1
    }
    val nTotal = quotas.sum
    val D = new Array[Long](nTotal)
    val E = new Array[Array[Byte]](nTotal)
    // One pass over the n_w positions: the active-block pointer p (trusted memory, like Next-Fit's j in Alg. 5 L6-14)
    // moves to the next listed block when position i reaches the end of the current one. Same work at every position.
    var p = 0
    var i = 0
    while (i < nw) {
        p += (blockEnd(p) - 1 - i) >>> 31
        D(i) = (sMeta(i) & 0xFFFFFFFF00000000L) | ((i + blockShift(p)).toLong & 0xFFFFFFFFL)
        E(i) = sRecords(i)
        i += 1
    }

    // ===========================================================================================
    // [Alg. 5 L21-22] Keyless dummies.
    fillDummies(D, E, nw, numFields, recordBytes)
    // [Alg. 5 L24] Reverse compaction.
    val compactStart = System.nanoTime()
    ReverseORCOMPACT_Record.run(D, E, 0, D.length)
    val compactEnd = System.nanoTime()
    // [Alg. 5 L25-26] Partitions by position.
    val partitions = cut(D, E, quotas)
    val splitEnd = System.nanoTime()

    // The iterator's pull time was already charged to OALLOC_IN. Keep it out of the build detail.
    if (dbgBuildNonPullPw != null)
      dbgBuildNonPullPw.addHere(math.max(0L, sortStart - buildStart - pullNanos) + (compactStart - sortEnd))
    if (dbgSortPw != null) dbgSortPw.addHere((sortEnd - sortStart) + (compactEnd - compactStart))
    if (dbgSplitPw != null) dbgSplitPw.addHere(splitEnd - compactEnd)

    // return Part_1...Part_r and RealCnt
    (partitions, real_counts)
  }

  // ======================================================================================================
  // [Helpers of runOALLOC]
  // ======================================================================================================

  /** The n_w reals of this weaver as (meta = key << 32, record), ready for OSORT, and the nanoseconds of the pulls. */
  private[Rya] def readReals(
      iter: Iterator[(Int, Array[Byte])],
      nw: Int,
      wIdx: Int,
      dbgIn: org.apache.spark.util.LongAccumulator,
      dbgInPw: PerWorkerAcc,
      dbgInThreadCpuPw: PerWorkerAcc
  ): (Array[Long], Array[Array[Byte]], Long) = {
    val sMeta = new Array[Long](nw)
    val sRecords = new Array[Array[Byte]](nw)
    var i = 0
    // Timing boundary: TimedIO.pull charges the pull only; the loop below counts as phase CPU.
    val iterTimed = TimedIO.pull(iter, dbgIn, null, dbgInPw, null, dbgInThreadCpuPw)
    while (iterTimed.hasNext) {
        val tuple = iterTimed.next()
        if (i == nw) throw new IllegalStateException(s"weaver $wIdx holds more than its $nw records")
        sMeta(i) = (tuple._1.toLong << 32) | (0L << 31)
        sRecords(i) = tuple._2
        i += 1
    }
    if (i != nw) throw new IllegalStateException(s"weaver $wIdx read $i records, expected $nw")
    (sMeta, sRecords, iterTimed.nanos)
  }

  /** Empty slots after the first validCount: keyless dummies (payload -1, loc 0), a fresh filler each (one shared
    * reference would serialize shorter than separate objects). ReverseORCOMPACT_Record then moves every valid entry
    * to its destination. */
  private[Rya] def fillDummies(D: Array[Long], E: Array[Array[Byte]], validCount: Int, numFields: Int, recordBytes: Int): Unit = {
    var j = validCount
    while (j < D.length) {
        D(j) = 0xFFFFFFFF00000000L
        E(j) = FixedLengthText.filler(numFields, recordBytes)
        j += 1
    }
  }

  /** Partition z = the quota(z) slots of block z: its reals in key order, then its dummies (key Int.MaxValue). */
  private[Rya] def cut(D: Array[Long], E: Array[Array[Byte]], quotas: Array[Int]): Array[(Array[Int], Array[Array[Byte]])] = {
    val finalPartitions = new Array[(Array[Int], Array[Array[Byte]])](quotas.length)
    var off = 0
    for (z <- quotas.indices) {
        val size = quotas(z)
        val pKeys = new Array[Int](size)
        val pRecords = new Array[Array[Byte]](size)
        for (t <- 0 until size) {
            val payload = (D(off + t) >> 32).toInt
            // isDummy = 1 iff payload == -1
            val dummyMask = -(payload >>> 31)
            // Branchless CMOV. Use Int.MaxValue as Key to represent Dummy element
            pKeys(t) = (Int.MaxValue & dummyMask) | (payload & ~dummyMask)
        }
        // Native memory copy instead of iterating element by element
        System.arraycopy(E, off, pRecords, 0, size)
        finalPartitions(z) = (pKeys, pRecords)
        off += size
    }
    finalPartitions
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

    // We initialize last_key as `k_len + j` (Alg. 5 L3-5): a reducer that gets NO real key keeps this
    // virtual key, which is larger than every real key.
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
