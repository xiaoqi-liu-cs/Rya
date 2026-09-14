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
      iter: Iterator[(Int, Array[String])],
      localHistogram: Array[Int],
      globalHistogram: Array[Int],
      numReducers: Int,
      numWeavers: Int,
      alpha: Double,
      numFields: Int,
      nGlobalTotal: Int,
      wIdx: Int,  // Current Weaver ID
      // Time spent pulling this weaver's records out of the shuffle reader, reported separately
      // from the algorithm's own CPU. null disables the measurement.
      dbgIn: org.apache.spark.util.LongAccumulator = null
  ): Array[(Array[Int], Array[Array[String]])] = {
  
    // Calculate precise 'nw' implicitly from local histogram sum
    val nw = localHistogram.sum
    val nr_global = math.ceil(alpha * nGlobalTotal / numReducers).toInt
    
    // ===========================================================================================
    // [OALLOC Phase 1] Compute Next-Fit, get last_key, D_Arr, and real_counts (Optional).
    var (nr_global_final, last_key, d_Arr, _) = computeNextFit(localHistogram, globalHistogram, numReducers, nr_global)

    // ===========================================================================================
    // [OALLOC Phase 2] Padding Dummies to L_w based on D_Arr & last_key
    // Deterministic Exact Padding for Power-of-2 Bounds
    // We calculate EXACTLY how many dummies this specific Weaver needs to generate.
    val gen_dummies = new Array[Int](numReducers)
    // Variables (C_tot, N, W) are PUBLIC metadata. No secret keys or records are accessed here.
    val C_tot = numReducers.toLong * nr_global.toLong
    val N = nGlobalTotal.toLong
    val W = numWeavers.toLong

    // 1. Compute dummy start index for this wIdx by accumulating D_i for all Weavers before it
    // This loop depends strictly on `wIdx` (a public spatial identifier).
    // The sizes `C_i` and `n_i` are computed using public Round-Robin distribution formulas.
    // Since the loop execution count and mathematical operations are independent of the underlying 
    // secret dataset, an adversary observing the CPU instruction trace learns nothing about the real data.
    var dummy_start_idx = 0L
    for (i <- 0 until wIdx) {
        val C_i = C_tot / W + (if (i < C_tot % W) 1L else 0L)
        val n_i = N / W + (if (i < N % W) 1L else 0L) // Round-Robin determinism guarantees this!
        dummy_start_idx += (C_i - n_i)
    }

    // 2. Compute exact dummies needed for THIS Weaver
    // `my_dummy_count` dictates the exact number of dummy records 
    // to append. Calculated using public constants (wIdx, C_tot, N, W)
    val my_C = C_tot / W + (if (wIdx < C_tot % W) 1L else 0L)
    val my_n = N / W + (if (wIdx < N % W) 1L else 0L)
    val my_dummy_count = my_C - my_n

    // 3. Map my_dummy_count to the correct reducers using the global d_Arr dummy demands
    var current_global_dummy = 0L
    for (j <- 0 until numReducers) {
        val d_val = d_Arr(j).toLong
        val d_start = current_global_dummy
        val d_end = current_global_dummy + d_val

        // Find intersection of [d_start, d_end) and [dummy_start_idx, dummy_start_idx + my_dummy_count)
        val overlap_start = math.max(d_start, dummy_start_idx)
        val overlap_end = math.min(d_end, dummy_start_idx + my_dummy_count)
        val overlap = math.max(0L, overlap_end - overlap_start).toInt

        gen_dummies(j) = overlap
        current_global_dummy += d_val
    }

    // Allocate exact memory (SoA)
    // By design, N_total will EXACTLY equal my_C (e.g., exactly 2^21), completely eradicating any +x spillover!
    val N_total = my_C.toInt
    var L_w_meta = new Array[Long](N_total)
    var L_w_records = new Array[Array[String]](N_total)
    
    // Populate real items directly from Spark Iterator into OSORT Arrays
    var i = 0
    val tDbgIn = System.nanoTime()
    while (iter.hasNext) {
        val tuple = iter.next()
        val key = tuple._1
        val record = tuple._2
        // Pack Real items: Key in high 32 bits, isDummy (0L) in bit 31
        L_w_meta(i) = (key.toLong << 32) | (0L << 31)
        L_w_records(i) = record
        i += 1
    }
    if (dbgIn != null) dbgIn.add(System.nanoTime() - tDbgIn)

    // Use shared dummy for massive memory reduction
    val sharedDummyRecordStr = Array.fill(numFields)("DUMMY")
    // `i` is exactly `my_n` after the Iterator loop
    var writeIdx = i 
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
    // L_w := OSORT(L_w) /* by keys */
    OSORT_Record.runOSORT(L_w_meta, L_w_records)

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
    
    val finalPartitions = new Array[(Array[Int], Array[Array[String]])](numReducers)
    var currentOffset = 0
    // STEP 2: Strict Sequential allocation
    for (r <- 0 until numReducers) {
        val size = counts(r)
        val pKeys = new Array[Int](size)
        val pRecords = new Array[Array[String]](size)
        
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
      f"        Set ALPHA to at least $recommended%.2f in run_Rya_Jobs.sh (or -DALPHA)%n" +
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
    // asked for, and its numbers are not comparable to any other.
    requireAlphaFits(globalHistogram, numReducers, nr_global)

    val adjustedNrGlobal = nr_global

    // ======================================================================================================
    // Start Next-Fit
    val k_len = globalHistogram.length
    
    // We initialize first_key as `k_len + j`. If a reducer gets NO real keys,
    // its dummies will use this virtual key, mapping flawlessly into the extended R_Arr!
    val last_key = Array.tabulate(numReducers)(j => k_len + j)
    val real_counts = Array.fill(numReducers)(0) // Stores Local Counts
    val d_Arr = Array.fill(numReducers)(adjustedNrGlobal)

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
            
            d_Arr(j) -= isTarget * freq_global
            // Assuming local freq is passed down or using global freq as substitute
            real_counts(j) += isTarget * freq_local 
        }
    }
    
    for (j <- 0 until numReducers) {
        // bitwise trick or math.max is fine here
        d_Arr(j) = math.max(0, d_Arr(j))
    }
    
    (adjustedNrGlobal, last_key, d_Arr, real_counts)
  }
  // ======================================================================================================
}
