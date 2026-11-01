package Rya

import java.io.{File, PrintWriter}


// Implementation of Oblivious Balanced Allocation (OALLOC), paper Alg. 5. The benchmark plays one weaver; the caller
// passes the global histogram.
//   Phase 1 (Alg. 5 L1-14)   Next-Fit over the global histogram at capacity n_r: last_key, and this weaver's RealCnt.
//   Phase 2 (Alg. 5 L15-18)  dummies with key last_key(j) for reducer j (OALLOC_SECURITY below).
//   Phase 3 (Alg. 5 L19)     OSORT the reals and the dummies by key (a real sorts before a dummy of the same key).
//   Phase 4 (Alg. 5 L20-24)  partition j = the pairs with last_key(j-1) < key <= last_key(j).
// Options (read like OSORT_ALGO):
//   OALLOC_SECURITY = "lambda"  (default) the paper's padding (Thm. 5.4, Alg. 5 L2): D_Arr[j] = C(lambda) - RealCnt[j],
//                               C(lambda) = ceil(n_r/w + s(lambda)), s(lambda) = sqrt(4 lambda n_r / w) + 2 lambda, so the
//                               weaver sends exactly C(lambda) pairs to every reducer; RealCnt[j] > C(lambda) aborts
//                               (Alg. 5 L12-13).
//   OALLOC_SECURITY = "off"     the previous padding, unchanged: n_r - C_j coin flips per reducer j, each adding a
//                               dummy with probability 1/w (as the EnigMap arm pads).
//   LAMBDA                      the statistical security parameter (default 20).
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

  // -DOALLOC_SECURITY=lambda|off and -DLAMBDA; empty means the default.
  def security: String = prop("OALLOC_SECURITY", SECURITY_LAMBDA)
  def lambdaOn: Boolean = security == SECURITY_LAMBDA
  def lambda: Double = prop("LAMBDA", "20").toDouble

  /** Rejects a misspelled OALLOC_SECURITY or a non-positive LAMBDA before the run starts. */
  def requireValidOptions(): Unit = {
    require(SECURITIES.contains(security), s"OALLOC_SECURITY must be ${SECURITIES.mkString(" or ")}, got '$security'")
    require(lambda > 0, s"LAMBDA must be positive, got $lambda")
  }

  /** The LAMBDA column of the CSV: the value with OALLOC_SECURITY=lambda, empty with "off". */
  def lambdaLabel: String = if (lambdaOn) f"$lambda%.0f" else ""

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

  // A weaver holding more reals for a reducer than C(lambda) cannot pad that pair down to it (Alg. 5 L12-13).
  def requireQuotaFits(gen_dummies: Array[Int], quota: Int): Unit = {
    val j = gen_dummies.indexWhere(_ < 0)
    if (j >= 0) throw new IllegalStateException(
      s"the weaver holds ${quota - gen_dummies(j)} real pairs for reducer $j, more than its quota of $quota. " +
      "Raise LAMBDA (or ALPHA) and re-run.")
  }

  // ======================================================================================================
  def runOALLOC(
      inKeys: Array[Int],
      inRecords: Array[Array[String]],
      localHistogram: Array[Int],
      globalHistogram: Array[Int],
      numReducers: Int,
      numWeavers: Int,
      alpha: Double,
      numFields: Int,
      metrics: AllocationMetrics = null
  ): (Array[Int], Array[(Array[Int], Array[Boolean], Array[Array[String]])]) = {
    val nw = inKeys.length
    val n_global = globalHistogram.sum
    val nr_global = math.ceil(alpha * n_global / numReducers).toInt

    println("      ┌── [CONFIGURATION] ─────────────────────────────────────────────")
    println(s"      │ localRecords n_w: $nw | numReducers: $numReducers | numWeavers: $numWeavers | Alpha: $alpha")
    println(s"      │ globalRecords: n = $n_global")
    println(s"      │ Each reducer will receive in total n_r = ($alpha * $n_global / $numReducers) = $nr_global records from $numWeavers Weavers.")
    println(s"      │ OALLOC_SECURITY: $security" + (if (lambdaOn) s" (LAMBDA = $lambdaLabel)" else " (coin-flip padding)"))
    println("      └────────────────────────────────────────────────────────────────")

    // ===========================================================================================
    // [OALLOC Phase 1] Compute Next-Fit, get last_key, D_Arr, and real_counts.
    val tNextFitStart = System.nanoTime()
    var (nr_global_final, last_key, d_Arr, real_counts) = computeNextFit(localHistogram, globalHistogram, numReducers, nr_global)
    println(s"      nr_global_final = $nr_global_final")
    if (metrics != null) metrics.nextFitTime += (System.nanoTime() - tNextFitStart)

    // ===========================================================================================
    // [OALLOC Phase 2] Padding Dummies to L_w based on D_Arr & last_key
    val gen_dummies = new Array[Int](numReducers)
    if (lambdaOn) {
        // OALLOC_SECURITY=lambda (Alg. 5 L2, L16): D_Arr[j] = C(lambda) - RealCnt[j] dummies, so the weaver sends exactly
        // C(lambda) pairs to every reducer, real or dummy; RealCnt[j] > C(lambda) aborts (Alg. 5 L12-13).
        val quota = pairQuotaLambda(nr_global_final, numWeavers, lambda)
        for (j <- 0 until numReducers) gen_dummies(j) = quota - real_counts(j)
        requireQuotaFits(gen_dummies, quota)
        println(s"      OALLOC_SECURITY=lambda (LAMBDA = $lambdaLabel): C(lambda) = $quota pairs per reducer, " +
                s"N_total = ${numReducers.toLong * quota}")
    } else {
        // OALLOC_SECURITY=off: the previous padding, unchanged.
        val w_prob = 1.0 / numWeavers.toDouble

        // Count flip coin to get the number of dummies we need first
        for (j <- 0 until numReducers) {
            val d_val = d_Arr(j)
            var dummiesAddedLocally = 0
            // Loop exactly d_val times (public config). Strictly branchless.
            for (_ <- 0 until d_val) {
                val coinResult = if (scala.util.Random.nextDouble() < w_prob) 1 else 0
                dummiesAddedLocally += coinResult
            }
            gen_dummies(j) = dummiesAddedLocally
        }
    }

    // Allocate exact memory (SoA)
    val N_total = nw + gen_dummies.sum
    var L_w_meta = new Array[Long](N_total)
    var L_w_records = new Array[Array[String]](N_total)

    System.arraycopy(inRecords, 0, L_w_records, 0, nw)

    // Pack Real items: Key in high 32 bits, isDummy (0L) in bit 31
    for (i <- 0 until nw) {
        L_w_meta(i) = (inKeys(i).toLong << 32) | (0L << 31)
    }

    // Use shared dummy for massive memory reduction
    val sharedDummyRecordStr = Array.fill(numFields)("")
    var writeIdx = nw
    for (j <- 0 until numReducers) {
        val dKey = last_key(j).toLong
        for (_ <- 0 until gen_dummies(j)) {
            // Pack Dummy items: Key in high 32 bits, isDummy (1L) in bit 31
            L_w_meta(writeIdx) = (dKey << 32) | (1L << 31)
            L_w_records(writeIdx) = sharedDummyRecordStr
            writeIdx += 1
        }
    }

    // ===========================================================================================
    // [OALLOC Phase 3] OSORT by Key (Handles Reals + Dummies with keys \in last_key)

    val tOsortKeyStart = System.nanoTime()
    // L_w := OSORT(L_w) /* by keys */
    OSORT_Record.runOSORT(L_w_meta, L_w_records)
    if (metrics != null) metrics.osortByKeyTime += (System.nanoTime() - tOsortKeyStart)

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

    val finalPartitions = new Array[(Array[Int], Array[Boolean], Array[Array[String]])](numReducers)
    var currentOffset = 0
    // STEP 2: Strict Sequential allocation
    for (r <- 0 until numReducers) {
        val size = counts(r)

        val pKeys = new Array[Int](size)
        val pIsDummies = new Array[Boolean](size)
        val pRecords = new Array[Array[String]](size)

        // Since OSORT perfectly clustered the elements and boundary sizes are public (computed obliviously),
        // we extract the partitions using deterministic block copy. Zero instruction branch leakage.
        // Unpack from Meta during partition extraction
        for (i <- 0 until size) {
            val srcIdx = currentOffset + i
            val meta = L_w_meta(srcIdx)

            pKeys(i) = (meta >>> 32).toInt
            pIsDummies(i) = ((meta >>> 31) & 1L) == 1L
            pRecords(i) = L_w_records(srcIdx)
        }

        finalPartitions(r) = (pKeys, pIsDummies, pRecords)
        currentOffset += size
    }

    // Free Memory
    L_w_meta = null; L_w_records = null

    // return Part_1...Part_r, along with real_counts...
    (real_counts, finalPartitions)
  }
  // ======================================================================================================

  // [Check 5] OALLOC_SECURITY=lambda: every partition holds exactly C(lambda) pairs. With "off" the coin flips make
  // the partition sizes random, so there is no fixed size to check.
  def checkQuotas(
      finalPartitions: Array[(Array[Int], Array[Boolean], Array[Array[String]])],
      globalHistogram: Array[Int],
      numReducers: Int,
      numWeavers: Int,
      alpha: Double
  ): Unit = {
    if (!lambdaOn) {
      println(s"  [i] Check 5 not applicable: OALLOC_SECURITY=off pads with coin flips (partition sizes " +
              s"${finalPartitions.map(_._1.length).mkString("[", ", ", "]")}).")
      return
    }
    val nr = math.ceil(alpha * globalHistogram.sum / numReducers).toInt
    val quota = pairQuotaLambda(nr, numWeavers, lambda)
    val sizes = finalPartitions.map(_._1.length)
    if (sizes.forall(_ == quota))
      println(Console.GREEN + s"  [✓] Check 5 Passed: every partition holds exactly C(lambda) = $quota pairs." + Console.RESET)
    else
      println(Console.RED + s"  [X] Check 5 Failed: partition sizes ${sizes.mkString(",")}, C(lambda) = $quota." + Console.RESET)
  }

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
  def requireAlphaFits(globalHistogram: Array[Int], numReducers: Int, nr_global: Int): Unit = {
    val n_global = globalHistogram.sum
    if (n_global <= 0 || globalHistogram.isEmpty) return

    val maxFreq = globalHistogram.max
    if (nr_global >= maxFreq && checkFit(globalHistogram, numReducers, nr_global)) return

    val neededNr = minFeasibleNr(globalHistogram, numReducers)
    val currentAlpha = (nr_global.toDouble * numReducers) / n_global
    val neededAlpha = (neededNr.toDouble * numReducers) / n_global
    // Round the recommendation UP to 2 decimals so pasting it back is guaranteed
    // to clear the bar rather than land just under it.
    val recommended = math.ceil(neededAlpha * 100.0) / 100.0

    val reason =
      if (nr_global < maxFreq)
        f"the most frequent key has $maxFreq values, which alone exceeds n_r = $nr_global"
      else
        f"Next-Fit needs more than numReducers = $numReducers bins at n_r = $nr_global"

    throw new IllegalArgumentException(
      f"%n" +
      f"      ============================================================%n" +
      f"      [ERROR] ALPHA is too small for this input.%n" +
      f"      ============================================================%n" +
      f"        Reason        : $reason.%n" +
      f"        n             : $n_global%n" +
      f"        numReducers   : $numReducers%n" +
      f"        max h(k)      : $maxFreq%n" +
      f"        current ALPHA : $currentAlpha%.4f   ->  n_r = $nr_global%n" +
      f"        minimum ALPHA : $neededAlpha%.4f   ->  n_r = $neededNr%n" +
      f"%n" +
      f"        Set ALPHA to at least $recommended%.2f in run_OALLOC.sh (or -DALPHA)%n" +
      f"        and re-run.%n" +
      f"      ============================================================")
  }

  // ======================================================================================================
  // [Next Fit Strategy Calculation]
  def computeNextFit(
      localHistogram: Array[Int],
      globalHistogram: Array[Int],
      numReducers: Int,
      nr_global: Int
  ): (Int, Array[Int], Array[Int], Array[Int]) = {
    // ======================================================================================================
    // Check whether the configured alpha works for this input. If it does not,
    // stop and tell the user which alpha to use, instead of silently raising
    // nr_global behind their back: the run would then no longer be the run they
    // asked for, and the numbers it produces are not comparable to any other.
    requireAlphaFits(globalHistogram, numReducers, nr_global)

    val adjustedNrGlobal = nr_global

    // ======================================================================================================
    // Start Next-Fit
    val k_len = globalHistogram.length

    // We initialize first_key as `k_len + j`. If a reducer gets NO real keys,
    // its dummies will use this virtual key, mapping flawlessly into the extended R_Arr!
    val last_key = Array.tabulate(numReducers)(j => k_len + j)
    val real_counts = Array.fill(numReducers)(0) // Stores Local Counts
    val C_Arr = Array.fill(numReducers)(0)       // Stores Global Counts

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

            C_Arr(j) += isTarget * freq_global
            // Assuming local freq is passed down or using global freq as substitute
            real_counts(j) += isTarget * freq_local
        }
    }

    // D_Arr[j] := n_r - C_j
    val d_Arr = new Array[Int](numReducers)
    for (j <- 0 until numReducers) {
        d_Arr(j) = math.max(0, adjustedNrGlobal - C_Arr(j))
    }

    (adjustedNrGlobal, last_key, d_Arr, real_counts)
  }
  // ======================================================================================================

  // ======================================================================================================
  // [STAGE: Correctness Validation]
  // Separated into its own cleanly callable function.
  def checkCorrectness(
      finalPartitions: Array[(Array[Int], Array[Boolean], Array[Array[String]])],
      origKeys: Array[Int]
  ): Unit = {
    println(Console.MAGENTA + "\n=========================================================================")
    println("CORRECTNESS CHECK")
    println("=========================================================================" + Console.RESET)

    var passed = true

    // Get histogram from original data.
    var maxKey = if (origKeys.isEmpty) 0 else origKeys.max
    var originalRealCount = origKeys.length

    val origFreq = new Array[Int](maxKey + 1)
    for (i <- 0 until origKeys.length) {
       origFreq(origKeys(i)) += 1
    }

    // Get histogram from the partitioned data.
    val distFreq = new Array[Int](maxKey + 1)
    val keyToReducerMap = new Array[Int](maxKey + 1)
    java.util.Arrays.fill(keyToReducerMap, -1)

    var distributedRealCount = 0
    var keysIsolated = true
    var dummyOrderingCorrect = true

    for (rIdx <- 0 until finalPartitions.length) {
      val (pKeys, pIsDummies, _) = finalPartitions(rIdx)
      var seenDummy = false

      for (i <- 0 until pKeys.length) {
        if (pIsDummies(i)) {
            seenDummy = true
        } else {
            if (seenDummy) {
                println(Console.RED + s"  [X] FATAL: Real record found AFTER a Dummy record in Reducer $rIdx!" + Console.RESET)
                dummyOrderingCorrect = false
            }

            val k = pKeys(i)
            if (k <= maxKey) distFreq(k) += 1
            distributedRealCount += 1

            if (k <= maxKey && keyToReducerMap(k) != -1 && keyToReducerMap(k) != rIdx) {
              println(Console.RED + s"  [X] Check 3 Failed: Key $k was found in Reducer ${keyToReducerMap(k)} AND Reducer $rIdx." + Console.RESET)
              keysIsolated = false
            } else if (k <= maxKey) {
              keyToReducerMap(k) = rIdx
            }
        }
      }
    }

    // Check 1: Length Conservation
    if (originalRealCount == distributedRealCount) {
      println(Console.GREEN + s"  [✓] Check 1 Passed: Total real records distributed ($distributedRealCount) matches original input." + Console.RESET)
    } else {
      println(Console.RED + s"  [X] Check 1 Failed: Expected $originalRealCount real records, but found $distributedRealCount." + Console.RESET)
      passed = false
    }

    // Check 2: Content Conservation
    var contentMatches = true
    for (k <- 0 to maxKey) {
      if (origFreq(k) != distFreq(k)) contentMatches = false
    }
    if (contentMatches) {
      println(Console.GREEN + "  [✓] Check 2 Passed: Content Conservation. Exact frequencies match (No data corrupted, duplicated or lost)." + Console.RESET)
    } else {
      println(Console.RED + "  [X] Check 2 Failed: Data corruption detected! Original and Distributed key frequencies do not match." + Console.RESET)
      passed = false
    }

    // Check 3: Atomicity
    if (keysIsolated) {
      println(Console.GREEN + "  [✓] Check 3 Passed: All keys are strictly isolated to a single Reducer (No split keys)." + Console.RESET)
    } else {
      passed = false
    }

    // Check 4: Dummy Positioning
    if (dummyOrderingCorrect) {
      println(Console.GREEN + "  [✓] Check 4 Passed: All Dummy records perfectly sank to the end of their respective Reducers." + Console.RESET)
    } else passed = false

  }
  // ======================================================================================================
}
