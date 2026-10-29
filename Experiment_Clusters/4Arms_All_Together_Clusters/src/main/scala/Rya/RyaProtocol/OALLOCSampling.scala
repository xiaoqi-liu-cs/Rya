package Rya

/**
 * OALLOC for the SAMPLED histogram (SAMPLING=true), step 3.4: the counterpart of OALLOC (SAMPLING=false).
 * Paper: Alg. 6 L9-12 with the allocation of Alg. 5.
 *
 * last_key comes from the sampled Next-Fit (SampledHistogram.nextFit). This weaver's RealCnt is not known in advance
 * (the sampled histogram is an estimate); it is counted in the pass after the OSORT (Alg. 6 L10). The expansion and
 * the cut are OALLOC's.
 *
 *   1  OSORT the n_w reals by key.
 *   2  One pass over the sorted reals. A real with key K belongs to the first reducer z with K <= last_key[z], found
 *      by a branchless binary search over last_key with a fixed number of steps, ceil(log2 r). It goes to
 *      QOff[z] + cnt[z] (QOff[z] = quota(0) + ... + quota(z-1), public; cnt[z] = the reals of R_z met so far, i.e. its
 *      rank in the block, since the list is sorted), then cnt[z]++. At the end cnt = RealCnt.
 *      RealCnt[z] > quota(z) aborts before anything is placed (Alg. 5 L12-13).
 *   3  Keyless dummies, reverse compaction and the cut by position (OALLOC.expand / cut, Alg. 5 L21-22, L24-26).
 *
 * The quotas are C~(lambda) for every pair with OALLOC_SECURITY=lambda (RyaProtocolSampling computes it from
 * n_r~ = n_r + 2 eps), or split quotaTotal = n_r exactly as in OALLOC with OALLOC_SECURITY=off.
 *
 * Oblivious: every real does the same work (ceil(log2 r) search steps, one counter update); last_key, QOff and cnt are
 * O(r) arrays in trusted memory, indexed by secret values as in the paper's Next-Fit (Alg. 5 L6-14). A reducer without
 * a real of this weaver needs no special case (unlike a pointer that walks the reducers, which would have to skip
 * it). The sort, the compaction and the cut depend on n_w and the public quotas only. Cost per weaver:
 * OSORT(n_w) + O(n_w log r) + compaction(N_total).
 */
object OALLOCSampling {

  // Returns the partitions and this weaver's RealCnt.
  def runOALLOC(
      iter: Iterator[(Int, Array[Byte])],
      last_key: Array[Int],
      nw: Int,              // this weaver's pairs (n_w)
      quotaTotal: Int,      // OALLOC_SECURITY=off: n_r, split by OALLOC.pairQuota
      pairQuotaLam: Int,    // OALLOC_SECURITY=lambda: C~(lambda) for every pair
      numReducers: Int,
      numWeavers: Int,
      numFields: Int,
      recordBytes: Int,     // PUBLIC record length; every dummy is encoded to exactly this size
      wIdx: Int,            // Current Weaver ID
      dbgIn: org.apache.spark.util.LongAccumulator = null
  ): (Array[(Array[Int], Array[Array[Byte]])], Array[Int]) = {
    val r = numReducers
    val quotas = OALLOC.quotasFor(quotaTotal, pairQuotaLam, r, numWeavers, wIdx)
    // QOff[z]: where block z starts in the output (public).
    val qOff = new Array[Int](r)
    var nTotal = 0
    for (z <- 0 until r) { qOff(z) = nTotal; nTotal += quotas(z) }
    if (nw > nTotal) throw new IllegalStateException(s"weaver $wIdx holds $nw reals, more than its $nTotal slots")

    // [1] OSORT the n_w reals by key.
    val (sMeta, sRecords) = OALLOC.readReals(iter, nw, wIdx, dbgIn)
    OSORT_Record.runOSORT(sMeta, sRecords)

    // [2] One pass: reducer by binary search over last_key, destination QOff[z] + cnt[z] (Alg. 6 L10).
    val cnt = new Array[Int](r)
    val D = new Array[Long](nTotal)
    val E = new Array[Array[Byte]](nTotal)
    var i = 0
    while (i < nw) {
        val key = (sMeta(i) >>> 32).toInt
        // Branchless lower bound: the first z with key <= last_key[z] (last_key[r-1] is above every key).
        var base = 0
        var n = r
        while (n > 1) {                 // ceil(log2 r) steps, public
            val half = n >>> 1
            val lt = ((last_key(base + half).toLong - key.toLong) >>> 63).toInt   // 1 iff last_key[base + half] < key
            base += half & -lt
            n -= half
        }
        val z = base + ((last_key(base).toLong - key.toLong) >>> 63).toInt
        D(i) = (key.toLong << 32) | ((qOff(z) + cnt(z)).toLong & 0xFFFFFFFFL)
        E(i) = sRecords(i)
        cnt(z) += 1
        i += 1
    }
    // Alg. 5 L12-13: a reducer that got more reals from this weaver than its quota aborts, before anything is placed.
    OALLOC.requireQuotaFits(Array.tabulate(r)(z => quotas(z) - cnt(z)), quotas, wIdx)

    // [3] Keyless dummies, reverse compaction, partitions by position.
    OALLOC.expand(D, E, nw, numFields, recordBytes)
    (OALLOC.cut(D, E, quotas), cnt)
  }
}
