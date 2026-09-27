package Rya

import java.io.{File, PrintWriter}

/**
 * Implementation of Oblivious Balanced Allocation (OALLOC)
 * STRICTLY FOLLOWS RYA Algorithm
 */
object OALLOC {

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
      dbgBuildNonPullPw: PerWorkerAcc = null,
      dbgSortPw: PerWorkerAcc = null,
      dbgSplitPw: PerWorkerAcc = null
  ): Array[(Array[Int], Array[Array[Byte]])] = {

    val buildStart = System.nanoTime()

    val nr_global = math.ceil(alpha * nGlobalTotal / numReducers).toInt

    // ===========================================================================================
    // [OALLOC Phase 1] Next-Fit over the global histogram: last_key, and this weaver's real_counts.
    val (last_key, real_counts) = computeNextFit(localHistogram, globalHistogram, numReducers, numWeavers, nr_global)

    // ===========================================================================================
    // [OALLOC Phase 2] Pad every weaver -> reducer pair to a PUBLIC quota.
    // This weaver sends exactly pairQuota(w, j) pairs to reducer j, real or dummy, so the traffic matrix
    // depends only on (N, alpha, r, w). Summed over the weavers a reducer still receives nr_global pairs,
    // and summed over the reducers this weaver still holds exactly C_tot / w, so the total stays alpha * N.
    // (The paper tosses a 1/w coin per dummy instead, which balances the pairs only in expectation and
    // makes every total random.)
    val quotas = Array.tabulate(numReducers)(j => pairQuota(nr_global, numWeavers, wIdx, j))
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

    // ===========================================================================================
    // [OALLOC Phase 3] OSORT by Key (Handles Reals + Dummies with keys \in last_key)
    // L_w := OSORT(L_w) /* by keys */
    val buildEnd = System.nanoTime()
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

    // return Part_1...Part_r...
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

  // ======================================================================================================
  // [Per-Pair Padding] Everything here depends only on PUBLIC sizes (n_r, numWeavers, w, j).
  // ======================================================================================================

  // How many pairs weaver w sends to reducer j: floor(n_r / w), plus 1 for the (n_r mod w) weavers in a
  // cyclic window that starts at j * (n_r mod w). The windows of consecutive reducers tile the weavers in
  // order, so each reducer's quotas sum to n_r, and each weaver's quotas sum to exactly its share of
  // C_tot = r * n_r (C_tot / w, plus 1 for the first C_tot mod w weavers).
  def pairQuota(nr: Int, numWeavers: Int, w: Int, j: Int): Int = {
    val extra = nr % numWeavers
    nr / numWeavers + (if (Math.floorMod(w - j * extra, numWeavers) < extra) 1 else 0)
  }

  // Next-Fit fills a reducer with real pairs only up to this capacity, so that no weaver's share of a
  // reducer's reals exceeds its quota. The mapper shuffle deals pairs out round-robin, so a weaver's share
  // of a reducer's L reals deviates from L / w by about sqrt(L/w * (1 - 1/w)) <= sqrt(n_r/w * (1 - 1/w)).
  // PAIR_SLACK_SIGMAS of these deviations are reserved on every pair.
  val PAIR_SLACK_SIGMAS = 6.0
  def nextFitCapacity(nr: Int, numWeavers: Int): Int = {
    val sigma = math.sqrt(nr.toDouble / numWeavers * (1.0 - 1.0 / numWeavers))
    nr - numWeavers * math.ceil(PAIR_SLACK_SIGMAS * sigma).toInt
  }

  // A weaver holding more reals for a reducer than its quota cannot pad that pair down to the quota.
  // It takes a deviation beyond the reserve above, so this only guards against pathological input orders.
  def requireQuotaFits(gen_dummies: Array[Int], quotas: Array[Int], wIdx: Int): Unit = {
    val j = gen_dummies.indexWhere(_ < 0)
    if (j >= 0) throw new IllegalStateException(
      s"weaver $wIdx holds ${quotas(j) - gen_dummies(j)} real pairs for reducer $j, more than its quota of " +
      s"${quotas(j)}. Raise PAIR_SLACK_SIGMAS in OALLOC.scala (or ALPHA) and re-run.")
  }

  // ======================================================================================================
  // [Next Fit Strategy Calculation]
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
    val adjustedNrGlobal = nextFitCapacity(nr_global, numWeavers)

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
