package Rya

// Spark dependencies
import org.apache.spark.{SparkContext, HashPartitioner}
import org.apache.spark.rdd.RDD
// StorageLevel for memory optimization if memory is not enough
import org.apache.spark.storage.StorageLevel

/** What the correctness check of a sampled run needs; filled on the driver, used after the timed region. */
case class SampledDiag(
    concat: Array[Long],      // the concatenated local histograms every weaver received (step 3.2 input)
    lastKey: Array[Int],      // the Next-Fit result all weavers agreed on
    nGlobalTotal: Int,
    numWeavers: Int,
    sampleSizes: Array[Int],  // |L~_y| of every weaver, Bernoulli(beta) sample sizes (paper Sec. 5.4 Phase 2 (1))
    beta: Double,
    histPadding: Boolean,
    nrGlobal: Int,            // n_r = ceil(alpha * n / r)
    capacity: Int,            // Next-Fit capacity: n_r + eps (OALLOC_SECURITY=lambda) or SampledHistogram.sampledCapacity
    quotaTotal: Int,          // pairs every reducer receives: w * C~(lambda), or n_r (OALLOC_SECURITY=off)
    weaverSizes: Array[Int]   // n_w of every weaver (Step 1 is random, so n_w is Binomial(n, 1/w))
)

// =================================================================================================
// Rya with the SAMPLED histogram (SAMPLING=true), steps 3.1 - 3.4 of SampledHistogram.scala.
// RyaProtocol.runRya (SAMPLING=false) is NOT changed; RyaJobs calls this object only when SAMPLING=true.
// Steps 1 and 3.5 are copies of RyaProtocol; Steps 2 and 3 are new or differ where marked.
//
// Spark jobs:
//   job 1 (eager)  each weaver reads its keys, keeps each with probability BETA and builds the local
//                  histogram of its sample (3.1); the driver collects the w local histograms and broadcasts
//                  their concatenation: it relays the messages of "each weaver broadcasts its small histogram
//                  to the others" and merges nothing itself.
//   job 2 (eager)  each weaver builds h-hat (3.2), runs Next-Fit (3.3) and counts its real keys per
//                  reducer in one linear scan of its unsorted keys (3.4a, paper Sec. 5.4 Phase 3 (3)); it
//                  returns last_key and its r counts (2r Ints, fixed size). The driver sums the counts:
//                  real_counts, exact, for Global Median and the check.
//   job 3 (lazy)   OALLOCSampling (3.4) and the shuffle to the reducers, run by the reducer job.
// Timing: reading keys -> OHIST_IN; sampling, local histogram and h-hat -> OHIST; Next-Fit, the real
// counts and the allocation -> OALLOC, as Next-Fit is OALLOC's Phase 1 in RyaProtocol.
// =================================================================================================
object RyaProtocolSampling {

  def runRya(
      recordsRDD: RDD[(Int, Array[Byte])],
      config: RyaConfig,
      numFields: Int,
      metrics: RyaMetrics,
      nGlobalTotal: Int,
      recordBytes: Int   // PUBLIC wire size of every weaver -> reducer pair (FixedLengthText)
  )(implicit sc: SparkContext): (RDD[(Int, Array[Byte])], Array[Int], SampledDiag) = {

    val numWeavers = config.numWeavers
    val numReducers = config.numReducers
    val beta = config.beta
    val histPadding = config.histPadding
    val seed = config.globalSeed
    val samplingMethod = config.samplingMethod   // "ohist_without_oalign" (default) or "sort+count" (RyaConfig checked it)

    // PUBLIC sizes.
    val nr_global = math.ceil(config.alpha * nGlobalTotal / numReducers).toInt         // n_r, as in OALLOC
    // OALLOC_SECURITY=lambda (Thm. 5.6, paper Sec. 5.4 Phase 3 (2)):
    //   i) the next-fit capacity becomes n_r + eps, so that each reducer receives at most n_r~ = n_r + 2 eps real
    //      pairs, and every pair carries C~(lambda) = ceil(n_r~/w + s~(lambda)) pairs, s~(lambda) with n_r~.
    // With probability >= 1 - 2^-lambda every key range's estimate (h-hat, scaled) is within eps of its true count
    // (OALLOC.samplingEpsilon). Then a key (at most alpha * n / r = n_r pairs) is estimated below n_r + eps, so it
    // fits into one reducer, and a reducer filled up to an estimated n_r + eps holds fewer than n_r + 2 eps = n_r~
    // real pairs, the load C~(lambda) is computed for (Thm. 5.4 with n_r~). One eps of n_r~ is for the largest key's
    // estimate, the other for a full reducer's estimation error. Capacity n_r~ itself would let a reducer's true load
    // reach n_r~ + eps, beyond C~(lambda) (about 5% aborts per run at w = 8, beta = 0.01, lambda = 20). Every weaver
    // sends C~(lambda) pairs to every reducer whatever the capacity, so the capacity costs no communication
    // (OALLOC.sampledNextFitCapacity has the details).
    // OALLOC_SECURITY=off: no DELTA, every reducer receives exactly n_r pairs, as without sampling; the head-room for
    // the sampling error is a reserve inside n_r (SampledHistogram.sampledCapacity).
    val lambdaOn = OALLOC.lambdaOn
    val nrTilde = if (lambdaOn) OALLOC.sampledNrTilde(nr_global, nGlobalTotal, beta, OALLOC.lambda) else nr_global.toLong
    val pairQuotaLam = if (lambdaOn) OALLOC.pairQuotaLambda(nrTilde, numWeavers, OALLOC.lambda) else 0
    val capacity: Int =                                                                 // Next-Fit capacity
      if (lambdaOn) OALLOC.sampledNextFitCapacity(nr_global, nGlobalTotal, beta, OALLOC.lambda).toInt
      else SampledHistogram.sampledCapacity(nr_global, numWeavers, beta)
    val quotaTotal = nr_global                                                          // OALLOC_SECURITY=off: pairs per reducer
    val alpha = config.alpha
    // Pairs every reducer receives, for the check: w * C~(lambda), or n_r.
    val pairsPerReducer = if (lambdaOn) numWeavers * pairQuotaLam else quotaTotal
    if (lambdaOn) {
      val eps = OALLOC.samplingEpsilon(nr_global, nGlobalTotal, beta, OALLOC.lambda)
      println(f"      [OALLOC_SECURITY=lambda] lambda = ${OALLOC.lambda}%.0f, beta = $beta: n_r = $nr_global, eps = $eps%.0f, " +
              f"Next-Fit capacity n_r + eps = $capacity, n_r~ = n_r + 2 eps = $nrTilde, C~(lambda) = $pairQuotaLam per pair, " +
              f"$pairsPerReducer per reducer (${(pairsPerReducer.toDouble / nr_global - 1) * 100}%.2f%% above n_r)")
      // Thm. 5.6 assumes lambda >= 2 and beta >= (r + 1) (lambda + ln n) / n.
      val betaMin = (numReducers + 1) * (OALLOC.lambda + math.log(nGlobalTotal.toDouble)) / nGlobalTotal
      if (OALLOC.lambda < 2 || beta < betaMin)
        println(Console.YELLOW + f"      [OALLOC_SECURITY=lambda] Thm. 5.6 assumes lambda >= 2 and beta >= (r+1)(lambda+ln n)/n = " +
                f"$betaMin%.3g (lambda = ${OALLOC.lambda}%.0f, beta = $beta here): its 2^-lambda bound does not apply." + Console.RESET)
    }
    // Random distribution (paper Sec. 5, Phase 1), as in RyaProtocol: one SecureRandom seed per run.
    val diceSeed = OALLOC.newDiceSeed()

    // ===============================================================================================
    // Step 1: Random Shuffle (Mapper -> Weavers)   [copy of RyaProtocol, unchanged]
    // ===============================================================================================
    println(s"\n[RYA 1] Executing Distributed Equal-Length Uniform Shuffle across Mappers...")

    var recordsRDD_Shuffled = recordsRDD.zipWithIndex().mapPartitionsWithIndex { (mIdx, iter) =>
      val chunkSize = 100000 // Process 100k records at a time to prevent JVM OOM
      val buffer = new Array[(Int, (Int, Array[Byte]))](chunkSize)
      val rand = new scala.util.Random(42 ^ mIdx)
      // This mapper's die (as RyaProtocol)
      val dice = OALLOC.dice(diceSeed, mIdx)
      new Iterator[(Int, (Int, Array[Byte]))] {
        var bufferSize = 0 // How many valid items are currently in the buffer
        var bufferPtr = 0  // The pointer to the next item we should emit

        private def loadNextChunk(): Unit = {
          bufferSize = 0
          bufferPtr = 0
          while (iter.hasNext && bufferSize < chunkSize) {
            val tupleWithGlobalIdx = iter.next()
            val tuple = tupleWithGlobalIdx._1 // (Key, Record)
            // [RANDOM ROUTING] the die picks the weaver (zipWithIndex kept as in RyaProtocol)
            val targetWeaver = dice.nextInt(config.numWeavers)
            buffer(bufferSize) = (targetWeaver, tuple)
            bufferSize += 1
          }
          // Local Fisher-Yates shuffle. O(N) complexity
          for (i <- bufferSize - 1 to 1 by -1) {
            val j = rand.nextInt(i + 1)
            val temp = buffer(i)
            buffer(i) = buffer(j)
            buffer(j) = temp
          }
        }

        override def hasNext: Boolean = {
          if (bufferPtr >= bufferSize) loadNextChunk()
          bufferPtr < bufferSize
        }

        override def next(): (Int, (Int, Array[Byte])) = {
          if (!hasNext) throw new NoSuchElementException("End of Iterator")
          val result = buffer(bufferPtr)
          buffer(bufferPtr) = null // Explicitly free reference for GC!
          bufferPtr += 1
          result
        }
      }
    }.partitionBy(new org.apache.spark.HashPartitioner(config.numWeavers))
    .mapPartitions(_.map(_._2), preservesPartitioning = true)
    .persist(StorageLevel.MEMORY_AND_DISK_SER)


    // ===============================================================================================
    // Step 2 (3.1): Local sampled histograms, and their exchange.   [SAMPLING, new]
    // ===============================================================================================
    println(s"\n[RYA 2] Sampled histogram across ${config.numWeavers} Weavers: every pair kept with probability BETA = $beta, " +
            s"local histogram by SAMPLING_METHOD = $samplingMethod, HIST_PADDING = $histPadding")

    var localRDD = recordsRDD_Shuffled.mapPartitionsWithIndex { (wIdx, iter) =>
      val startOHIST = System.nanoTime()
      // Streaming read ONLY keys, as RyaProtocol's OHIST step does.
      val wKeysBuilder = scala.collection.mutable.ArrayBuilder.make[Int]()
      val iterTimed = TimedIO.pull(iter, metrics.ohistInAcc, null)
      while (iterTimed.hasNext) {
         wKeysBuilder += (iterTimed.next()._1)
      }
      val wKeys = wKeysBuilder.result()
      wKeysBuilder.clear()
      // 3.1 (paper Sec. 5.4 Phase 2 (1)): scan the n_w keys and keep each with probability BETA. The decisions read
      // only the PRG (GLOBAL_SEED ^ wIdx), never a key, so the sample size |L~_y| ~ Binomial(n_w, BETA) reveals nothing.
      val sample = SampledHistogram.sampleBernoulli(wKeys, beta, seed ^ wIdx)
      // (2): the local histogram of the sample, one entry per sampled pair (|L~_y| entries): OHIST lines 1-8 with
      // k = |L~_y| (SAMPLING_METHOD = ohist_without_oalign, default) or Sort-Count (OSORT + count); OHIST_METHOD
      // applies only when SAMPLING=false.
      val localHist = SampledHistogram.localHistogram(sample, sample.length, samplingMethod)
      metrics.ohistTimeAcc.add(System.nanoTime() - startOHIST)
      Iterator((wIdx, wKeys, localHist))
    }.persist(StorageLevel.MEMORY_AND_DISK_SER)

    // 3.2 exchange. [HIST_PADDING=true] every weaver sends its |L~_y| entries (paper Sec. 5.4 Phase 2 (2)); [false]
    // only its real entries. |L~_y|, the local histogram's length, also reaches the driver (for Sampled Check 1).
    val locals: Array[(Int, Int, Array[Long])] = localRDD.map { case (wIdx, _, h) =>
      (wIdx, h.length, if (histPadding) h else h.filter(_ != SampledHistogram.DUMMY))
    }.collect()
    // Driver: relays the w messages to every weaver; it merges nothing.
    val concat: Array[Long] = Array.concat(locals.map(_._3): _*)
    val sampleSizes = new Array[Int](numWeavers)
    for ((wIdx, s, _) <- locals) sampleSizes(wIdx) = s
    val concatBc = sc.broadcast(concat)
    println(s"      [RYA 2] every weaver receives the ${concat.length} entries of the ${numWeavers} local histograms")

    // OHIST has materialised recordsRDD_Shuffled; release the caller's byte cache, as RyaProtocol does.
    recordsRDD.unpersist(blocking = false)

    // ===============================================================================================
    // Step 2.5 (3.2 - 3.4a): h-hat, Next-Fit and the real counts at every weaver.   [SAMPLING, new]
    // ===============================================================================================
    var planRDD = localRDD.mapPartitions { it =>
      val (wIdx, wKeys, _) = it.next()
      // 3.2: OSORT + count over a private copy of the concatenation (no OCompact, see SampledHistogram 3.2).
      val startHat = System.nanoTime()
      val hHat = SampledHistogram.globalHistogram(concatBc.value.clone())
      metrics.ohistTimeAcc.add(System.nanoTime() - startHat)
      // 3.3 Next-Fit (OALLOC's Phase 1 in RyaProtocol) and 3.4a this weaver's real keys per reducer (RealCnt):
      // one linear scan of its n_w unsorted keys, one counter update per key (r counters in trusted memory).
      val startFit = System.nanoTime()
      SampledHistogram.requireFits(SampledHistogram.scaledCounts(hHat, beta), numReducers, capacity, alpha)
      val lastKey = SampledHistogram.nextFit(hHat, beta, numReducers, capacity)
      val realCounts = SampledHistogram.realCountsPerReducer(wKeys, lastKey)
      metrics.oallocTimeAcc.add(System.nanoTime() - startFit)
      Iterator((wIdx, lastKey, realCounts))
    }.persist(StorageLevel.MEMORY_AND_DISK_SER)

    val plans = planRDD.collect()
    val lastKey = plans(0)._2
    if (!plans.forall(p => java.util.Arrays.equals(p._2, lastKey)))
      throw new IllegalStateException("the weavers computed different last_key arrays from the same h-hat")
    // real_counts(j): the REAL pairs reducer j receives in total, exact (the sum of the weavers' own counts).
    val realCounts = new Array[Int](numReducers)
    for (p <- plans; j <- 0 until numReducers) realCounts(j) += p._3(j)
    // n_w of every weaver (its RealCnt sums to its keys), for Sampled Check 1.
    val weaverSizes = new Array[Int](numWeavers)
    for (p <- plans) weaverSizes(p._1) = p._3.sum
    localRDD.unpersist(blocking = false)
    localRDD = null
    if (lambdaOn)
      println(s"      [RYA 2] n_r = $nr_global, Next-Fit capacity n_r + eps = $capacity; every reducer receives " +
              s"$pairsPerReducer pairs (w * C~(lambda)), at most n_r~ = $nrTilde of them real")
    else
      println(s"      [RYA 2] n_r = $nr_global pairs per reducer, Next-Fit capacity = $capacity " +
              s"(n_r minus the reserve for the shuffle deviation and the sampling error)")


    // ===============================================================================================
    // Step 3 (3.4): RYA OALLOC (Balanced Allocation -> Reducers)
    // ===============================================================================================
    println(s"\n[RYA 3] Executing OALLOC distributed across ${config.numWeavers} Weavers...")

    var oallocResultRDD = planRDD.zipPartitions(recordsRDD_Shuffled, preservesPartitioning = true) { (planIter, recordsIter) =>
      if (planIter.hasNext) {
        val (wIdx, wLastKey, wRealCounts) = planIter.next()

        // ========================================
        // Record CPU +I/O time for OALLOC of local Weaver
        val startOALLOC = System.nanoTime()

        val partitions = OALLOCSampling.runOALLOC(
          recordsIter,
          wLastKey,
          wRealCounts,
          quotaTotal,
          pairQuotaLam,
          config.numReducers,
          config.numWeavers,
          numFields,
          recordBytes,
          wIdx,  // Current Weaver ID
          metrics.oallocInAcc
        )

        // End Record time for the current Weaver's OALLOC (CPU + I/O)
        metrics.oallocTimeAcc.add(System.nanoTime() - startOALLOC)
        // ========================================

        // Flatten the SoA partitions back to Tuples for Spark   [copy of RyaProtocol, unchanged]
        val TIMED_CHUNK = 65536
        partitions.indices.iterator.flatMap { rIdx =>
          val (pKeys, pRecords) = partitions(rIdx)
          // Free Memory
          partitions(rIdx) = null

          val size = pKeys.length
          (0 until size by TIMED_CHUNK).iterator.flatMap { off =>
            val tOut = System.nanoTime()
            val len = math.min(TIMED_CHUNK, size - off)
            val buf = new Array[(Int, (Int, Array[Byte]))](len)
            var i = 0
            while (i < len) { buf(i) = (rIdx, (pKeys(off + i), pRecords(off + i))); i += 1 }
            val dOut = System.nanoTime() - tOut
            metrics.oallocTimeAcc.add(dOut)   // part of the phase total
            metrics.oallocOutAcc.add(dOut)    // and separately attributed to output build
            buf.iterator
          }
        }
      } else Iterator.empty
    }


    // ===============================================================================================
    // Step 3.5: Final Distribution via Spark (Merge Reducer Inputs)   [copy of RyaProtocol, unchanged]
    // ===============================================================================================
    println("\n[RYA 3.5] Distributing Records to Final Reducers via Spark...")
    // Every weaver sends exactly C~(lambda) records to reducer j (pairQuota(quotaTotal, w, wIdx, j) with
    // OALLOC_SECURITY=off; OALLOCSampling).
    val finalReducerRDD = oallocResultRDD.partitionBy(new HashPartitioner(config.numReducers))
      .mapPartitions(_.map(_._2), preservesPartitioning = true)

    // Free Memory
    recordsRDD_Shuffled = null
    planRDD = null
    oallocResultRDD = null

    val diag = SampledDiag(concat, lastKey, nGlobalTotal, numWeavers, sampleSizes, beta, histPadding,
                           nr_global, capacity, pairsPerReducer, weaverSizes)
    (finalReducerRDD, realCounts, diag)
  }
}
