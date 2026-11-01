package Rya

/**
 * OALLOC for the SAMPLED histogram (SAMPLING=true), step 3.4. A copy of OALLOC.runOALLOC (Rya_Jobs,
 * 2026-09-23 revision) with one difference, marked [SAMPLING]: Phase 1 is not run here. last_key and this
 * weaver's real_counts come from the sampled Next-Fit (SampledHistogram.nextFit) and the weaver's own count of
 * its keys (SampledHistogram.realCountsPerReducer: one linear scan of its unsorted keys, paper Sec. 5.4, Phase 3 (3)).
 * The quotas (paper Sec. 5.4, Phase 3 (2)): OALLOC_SECURITY=lambda, C~(lambda) for every pair, computed by
 * RyaProtocolSampling from n_r~ = n_r + 2 eps (Thm. 5.6); OALLOC_SECURITY=off, quotaTotal = n_r split exactly as in
 * OALLOC (no DELTA): the head-room for the sampling error is the reserve inside the Next-Fit capacity
 * (SampledHistogram.sampledCapacity).
 * Phases 2-4 (dummies keyed by last_key, OSORT, extraction) are unchanged.
 */
object OALLOCSampling {

  def runOALLOC(
      iter: Iterator[(Int, Array[Byte])],
      last_key: Array[Int],
      real_counts: Array[Int],
      quotaTotal: Int,      // OALLOC_SECURITY=off: n_r, split by OALLOC.pairQuota
      pairQuotaLam: Int,    // OALLOC_SECURITY=lambda: C~(lambda) for every pair
      numReducers: Int,
      numWeavers: Int,
      numFields: Int,
      recordBytes: Int,   // PUBLIC record length; the shared dummy is encoded to exactly this size
      wIdx: Int,          // Current Weaver ID
      dbgIn: org.apache.spark.util.LongAccumulator = null
  ): Array[(Array[Int], Array[Array[Byte]])] = {

    // ===========================================================================================
    // [OALLOC Phase 2] Pad every weaver -> reducer pair to a PUBLIC quota.
    // C~(lambda) for every pair (OALLOC_SECURITY=lambda), or quotaTotal = n_r split exactly (off); an overflow aborts
    // as in OALLOC (requireQuotaFits, Alg. 5 L12-13).
    val quotas = OALLOC.quotasFor(quotaTotal, pairQuotaLam, numReducers, numWeavers, wIdx)
    val gen_dummies = Array.tabulate(numReducers)(j => quotas(j) - real_counts(j))
    OALLOC.requireQuotaFits(gen_dummies, quotas, wIdx)

    // Allocate exact memory (SoA)
    val N_total = quotas.sum
    var L_w_meta = new Array[Long](N_total)
    var L_w_records = new Array[Array[Byte]](N_total)

    // Populate real items directly from Spark Iterator into OSORT Arrays
    var i = 0
    // Timing boundary: TimedIO.pull charges the pull only; the loop below counts as phase CPU.
    val iterTimed = TimedIO.pull(iter, dbgIn, null)
    while (iterTimed.hasNext) {
        val tuple = iterTimed.next()
        val key = tuple._1
        val record = tuple._2
        // Pack Real items: Key in high 32 bits, isDummy (0L) in bit 31
        L_w_meta(i) = (key.toLong << 32) | (0L << 31)
        L_w_records(i) = record
        i += 1
    }
    // [SAMPLING] real_counts was counted from this weaver's keys before; the records must be the same ones.
    if (i != real_counts.sum)
      throw new IllegalStateException(s"weaver $wIdx read $i records, but its real_counts sum to ${real_counts.sum}")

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
    OSORT_Record.runOSORT(L_w_meta, L_w_records)

    // ======================================================================================================
    // [OALLOC Phase 4] Extracting Final Partitions & Distribute to Reducers  (unchanged)
    val counts = new Array[Int](numReducers)
    for (i <- 0 until N_total) {
        val key = (L_w_meta(i) >>> 32).toInt
        var found = 0
        for (r <- 0 until numReducers) {
            val diff = key.toLong - last_key(r).toLong - 1L
            val isLessEq = (diff >>> 63).toInt // If diff < 0, then it is 1.
            val matchR = isLessEq & (1 - found)
            counts(r) += matchR
            found |= matchR
        }
    }

    val finalPartitions = new Array[(Array[Int], Array[Array[Byte]])](numReducers)
    var currentOffset = 0
    for (r <- 0 until numReducers) {
        val size = counts(r)
        val pKeys = new Array[Int](size)
        val pRecords = new Array[Array[Byte]](size)
        for (i <- 0 until size) {
            val srcIdx = currentOffset + i
            val meta = L_w_meta(srcIdx)
            val k = (meta >>> 32).toInt
            val isDummy = ((meta >>> 31) & 1L).toInt
            val dummyMask = -isDummy
            // Branchless CMOV. Use Int.MaxValue as Key to represent Dummy element
            pKeys(i) = (Int.MaxValue & dummyMask) | (k & ~dummyMask)
        }
        System.arraycopy(L_w_records, currentOffset, pRecords, 0, size)
        finalPartitions(r) = (pKeys, pRecords)
        currentOffset += size
    }

    // Free Memory
    L_w_meta = null; L_w_records = null
    finalPartitions
  }
}
