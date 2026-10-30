package Rya

/**
 * Implementation of Oblivious Balanced Allocation (OALLOC): paper Alg. 5, as in Final-Rya's Rya_Jobs (2026-10-28).
 * The benchmark plays weaver 0 of numWeavers; the caller passes the global histogram.
 *
 * runOALLOC, against Alg. 5:
 *   L1-14   Next-Fit over the global histogram at capacity n_r (computeNextFit): last_key, and this weaver's RealCnt.
 *           L12-13: RealCnt[z] > quota(z) aborts (requireQuotaFits).
 *   L15     OSORT the n_w reals by key.
 *   L16-23  D_Arr[z] = quota(z) - RealCnt[z]. After the sort the reals of R_z are the positions [P_z, P_z + RealCnt[z]),
 *           P_z = RealCnt[1] + ... + RealCnt[z-1], and each moves by expf = D_Arr[1] + ... + D_Arr[z-1] (L19-20, L23).
 *           One pass over the n_w positions with an active-block pointer that advances at most once per position (the
 *           reducers without a real of this weaver are skipped beforehand). The other slots are the keyless dummies
 *           (L21-22), filled in one loop of public length r * quota - n_w instead of D_Arr[z] per reducer (same list).
 *   L24     ReverseORCOMPACT_Record moves every real to i + expf[i].
 *   L25-26  Partition z = the quota(z) slots of block z, by position: its reals in key order, then its dummies
 *           (key Int.MaxValue, the shared empty record, as the EnigMap arm's dummies).
 *
 * Options (read like OSORT_ALGO):
 *   OALLOC_SECURITY = "lambda"  (default) quota(z) = C(lambda) = ceil(n_r/w + s(lambda)) for every reducer,
 *                               s(lambda) = sqrt(4 lambda n_r / w) + 2 lambda (Thm. 5.4, Alg. 5 L2).
 *   OALLOC_SECURITY = "off"     the quotas split n_r exactly (pairQuota): n_r/w per reducer.
 *   LAMBDA                      the statistical security parameter (default 20).
 * Next-Fit packs up to n_r in both modes, as the EnigMap arm does: here every weaver holds the same keys (the global
 * histogram is w times the local one), so a weaver's share of a reducer is exactly 1/w of it and needs no reserve.
 *
 * Oblivious: the OSORT depends on n_w, the reverse compaction on N_total, the slot fill and the cut on the public
 * quotas; every position of the pass does the same constant work. The pass indexes two O(r) arrays by a secret
 * pointer, as the paper's Next-Fit (Alg. 5 L6-14) and computeNextFit (last_key(cappedReducer)): O(r) arrays (LastKey,
 * RealCnt) live in trusted memory. No loop runs a data-dependent number of times.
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

  // -DOALLOC_SECURITY=lambda|off and -DLAMBDA; empty means the default.
  def security: String = prop("OALLOC_SECURITY", SECURITY_LAMBDA)
  def lambdaOn: Boolean = security == SECURITY_LAMBDA
  def lambda: Double = prop("LAMBDA", "20").toDouble

  /** Rejects a misspelled OALLOC_SECURITY or a non-positive LAMBDA before the benchmark starts. */
  def requireValidOptions(): Unit = {
    require(SECURITIES.contains(security), s"OALLOC_SECURITY must be ${SECURITIES.mkString(" or ")}, got '$security'")
    require(lambda > 0, s"LAMBDA must be positive, got $lambda")
  }

  /** The LAMBDA column of benchmark_OALLOC.csv: the value with OALLOC_SECURITY=lambda, empty with "off". */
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

  // OALLOC_SECURITY=off: how many pairs weaver w sends to reducer j: floor(n_r / w), plus 1 for the (n_r mod w) weavers
  // in a cyclic window that starts at j * (n_r mod w), so each reducer's quotas sum to n_r (as Rya_Jobs' OALLOC).
  def pairQuota(nr: Int, numWeavers: Int, w: Int, j: Int): Int = {
    val extra = nr % numWeavers
    nr / numWeavers + (if (Math.floorMod(w - j * extra, numWeavers) < extra) 1 else 0)
  }

  /** The per-pair quotas of weaver wIdx: C(lambda) for every reducer, or pairQuota (OALLOC_SECURITY=off). */
  def quotasFor(nr: Int, pairQuotaLam: Int, numReducers: Int, numWeavers: Int, wIdx: Int): Array[Int] =
    if (lambdaOn) Array.fill(numReducers)(pairQuotaLam)
    else Array.tabulate(numReducers)(j => pairQuota(nr, numWeavers, wIdx, j))

  // A weaver holding more reals for a reducer than its quota cannot pad that pair down to the quota (Alg. 5 L12-13).
  def requireQuotaFits(d_Arr: Array[Int], quotas: Array[Int]): Unit = {
    val j = d_Arr.indexWhere(_ < 0)
    if (j >= 0) throw new IllegalStateException(
      s"the weaver holds ${quotas(j) - d_Arr(j)} real pairs for reducer $j, more than its quota of ${quotas(j)}. " +
      (if (lambdaOn) "Raise LAMBDA (or ALPHA)" else "Raise ALPHA") + " and re-run.")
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

    // ===========================================================================================
    // [Alg. 5 L1-14] Next-Fit over the global histogram: last_key, and this weaver's RealCnt (its n_w reals in all).
    val tNextFitStart = System.nanoTime()
    val (_, last_key, _, real_counts) = computeNextFit(localHistogram, globalHistogram, numReducers, nr_global)
    if (metrics != null) metrics.nextFitTime += (System.nanoTime() - tNextFitStart)

    // ===========================================================================================
    // [Alg. 5 L2, L18] Public per-pair quotas, D_Arr[z] = quota(z) - RealCnt[z]; RealCnt > quota aborts (L12-13).
    val quotas = quotasFor(nr_global, pairQuotaLambda(nr_global, numWeavers, lambda), numReducers, numWeavers, 0)
    val d_Arr = Array.tabulate(numReducers)(z => quotas(z) - real_counts(z))
    requireQuotaFits(d_Arr, quotas)
    if (real_counts.sum != nw)
      throw new IllegalStateException(s"the local histogram counts ${real_counts.sum} pairs, the weaver holds $nw")
    val N_total = quotas.sum
    println(s"      n_r = $nr_global, quota per reducer = ${quotas.mkString("[", ", ", "]")}" +
            (if (lambdaOn) f" (C(lambda), LAMBDA = $lambda%.0f)" else " (OALLOC_SECURITY=off)") + s", N_total = $N_total")

    // ===========================================================================================
    // [Alg. 5 L15] OSORT the n_w reals by key (copies: inKeys / inRecords are reused by every repetition).
    val sMeta = new Array[Long](nw)
    val sRecords = new Array[Array[String]](nw)
    System.arraycopy(inRecords, 0, sRecords, 0, nw)
    var i = 0
    while (i < nw) {
        // Pack Real items: Key in high 32 bits
        sMeta(i) = (inKeys(i).toLong << 32) | (0L << 31)
        i += 1
    }
    val tOsortKeyStart = System.nanoTime()
    OSORT_Record.runOSORT(sMeta, sRecords)
    if (metrics != null) metrics.osortByKeyTime += (System.nanoTime() - tOsortKeyStart)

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
    val D = new Array[Long](N_total)
    val E = new Array[Array[String]](N_total)
    // One pass over the n_w positions: the active-block pointer p (trusted memory, like Next-Fit's j in Alg. 5 L6-14)
    // moves to the next listed block when position i reaches the end of the current one. Same work at every position.
    var p = 0
    i = 0
    while (i < nw) {
        p += (blockEnd(p) - 1 - i) >>> 31
        D(i) = (sMeta(i) & 0xFFFFFFFF00000000L) | ((i + blockShift(p)).toLong & 0xFFFFFFFFL)
        E(i) = sRecords(i)
        i += 1
    }

    // ===========================================================================================
    // [Alg. 5 L21-22] Keyless dummies in the slots after the n_w reals: payload -1 (loc 0), the shared empty record.
    val sharedDummyRecordStr = Array.fill(numFields)("")
    var j = nw
    while (j < N_total) {
        D(j) = 0xFFFFFFFF00000000L
        E(j) = sharedDummyRecordStr
        j += 1
    }

    // ===========================================================================================
    // [Alg. 5 L24] Reverse compaction: every real moves to its destination.
    val tRevStart = System.nanoTime()
    ReverseORCOMPACT_Record.run(D, E, 0, N_total)
    if (metrics != null) metrics.revCompactTime += (System.nanoTime() - tRevStart)

    // ======================================================================================================
    // [Alg. 5 L25-26] Partition z = the quota(z) slots of block z, by position.
    val finalPartitions = new Array[(Array[Int], Array[Boolean], Array[Array[String]])](numReducers)
    var off = 0
    for (r <- 0 until numReducers) {
        val size = quotas(r)
        val pKeys = new Array[Int](size)
        val pIsDummies = new Array[Boolean](size)
        val pRecords = new Array[Array[String]](size)
        for (t <- 0 until size) {
            val payload = (D(off + t) >> 32).toInt
            // isDummy = 1 iff payload == -1
            val isDummy = payload >>> 31
            val dummyMask = -isDummy
            // Branchless CMOV. Use Int.MaxValue as Key to represent Dummy element
            pKeys(t) = (Int.MaxValue & dummyMask) | (payload & ~dummyMask)
            pIsDummies(t) = isDummy == 1
        }
        // Native memory copy instead of iterating element by element
        System.arraycopy(E, off, pRecords, 0, size)
        finalPartitions(r) = (pKeys, pIsDummies, pRecords)
        off += size
    }

    // return Part_1...Part_r, along with real_counts...
    (real_counts, finalPartitions)
  }
  // ======================================================================================================

  /** OALLOC's output shape: partition z holds exactly quota(z) pairs (C(lambda), or pairQuota with "off"). */
  def checkQuotas(
      finalPartitions: Array[(Array[Int], Array[Boolean], Array[Array[String]])],
      globalHistogram: Array[Int],
      numReducers: Int,
      numWeavers: Int,
      alpha: Double
  ): Unit = {
    val nr = math.ceil(alpha * globalHistogram.sum / numReducers).toInt
    val quotas = quotasFor(nr, pairQuotaLambda(nr, numWeavers, lambda), numReducers, numWeavers, 0)
    val sizes = finalPartitions.map(_._1.length)
    if (java.util.Arrays.equals(sizes, quotas))
      println(Console.GREEN + s"  [✓] Check 5 Passed: every partition holds exactly its quota (${quotas.mkString("[", ", ", "]")} pairs)." + Console.RESET)
    else
      println(Console.RED + s"  [X] Check 5 Failed: partition sizes ${sizes.mkString(",")}, quotas ${quotas.mkString(",")}." + Console.RESET)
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
