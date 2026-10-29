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
    padLocal: Int,            // P
    beta: Double,
    histPadding: Boolean,
    nrGlobal: Int,            // n_r = ceil(alpha * n / r)
    capacity: Int,            // Next-Fit capacity: n_r (OALLOC_SECURITY=lambda) or SampledHistogram.sampledCapacity
    quotaTotal: Int,          // pairs every reducer receives: w * C~(lambda), or n_r (OALLOC_SECURITY=off)
    weaverSizes: Array[Int]   // n_w of every weaver (Step 1 is random, so n_w is Binomial(n, 1/w))
)

// =================================================================================================
// Rya with the SAMPLED histogram (SAMPLING=true), steps 3.1 - 3.4 of SampledHistogram.scala.
// RyaProtocol.runRya (SAMPLING=false) is NOT changed; RyaJobs calls this object only when SAMPLING=true.
// Steps 1 and 3.5 are copies of RyaProtocol; Steps 2 and 3 are new or differ where marked.
//
// Spark jobs:
//   job 1 (eager)  each weaver reads its keys, samples, builds its local histogram (3.1); the driver
//                  collects the w local histograms and broadcasts their concatenation: it relays the
//                  messages of "each weaver broadcasts its small histogram to the others" and merges
//                  nothing itself.
//   job 2 (eager)  each weaver builds h-hat (3.2) and runs Next-Fit (3.3); it returns last_key and n_w
//                  (r + 1 Ints, fixed size).
//   job 3 (lazy)   OALLOCSampling (3.4) and the shuffle to the reducers, run by the reducer job. OALLOCSampling
//                  counts this weaver's reals per reducer after its OSORT (Alg. 6 L10) and returns them; the
//                  driver sums them (real_counts, exact) for Global Median and for CHECK_CORRECTNESS, after
//                  running OALLOC's map stage first (OALLOC.realCountsFromOALLOC).
// Timing: reading keys -> OHIST_IN; sampling, local histogram and h-hat -> OHIST; Next-Fit and the
// allocation -> OALLOC, as Next-Fit is OALLOC's Phase 1 in RyaProtocol.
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
    val padLocal = SampledHistogram.paddedLength(beta, nGlobalTotal, numWeavers)        // P
    val nr_global = math.ceil(config.alpha * nGlobalTotal / numReducers).toInt         // n_r, as in OALLOC
    // OALLOC_SECURITY=lambda (Thm. 5.6, Alg. 6 L9): Next-Fit packs h-hat up to n_r, every reducer has room for
    // n_r~ = n_r + 2 eps and every pair carries C~(lambda) = ceil(n_r~/w + s~(lambda)) pairs.
    // OALLOC_SECURITY=off: no DELTA, every reducer receives exactly n_r pairs, as without sampling; the head-room for
    // the sampling error is a reserve inside n_r (SampledHistogram.sampledCapacity).
    val lambdaOn = OALLOC.lambdaOn
    val nrTilde = if (lambdaOn) OALLOC.sampledNrTilde(nr_global, nGlobalTotal, beta, OALLOC.lambda) else nr_global.toLong
    val pairQuotaLam = if (lambdaOn) OALLOC.pairQuotaLambda(nrTilde, numWeavers, OALLOC.lambda) else 0
    val capacity =                                                                      // Next-Fit capacity
      if (lambdaOn) nr_global else SampledHistogram.sampledCapacity(nr_global, numWeavers, beta)
    val quotaTotal = nr_global                                                          // OALLOC_SECURITY=off: pairs per reducer
    val alpha = config.alpha
    // Pairs every reducer receives, for the check: w * C~(lambda), or n_r.
    val pairsPerReducer = if (lambdaOn) numWeavers * pairQuotaLam else quotaTotal
    if (lambdaOn)
      println(f"      [OALLOC_SECURITY=lambda] lambda = ${OALLOC.lambda}%.0f: n_r = $nr_global, n_r~ = n_r + 2 eps = $nrTilde, " +
              f"C~(lambda) = $pairQuotaLam per pair, $pairsPerReducer per reducer " +
              f"(${(pairsPerReducer.toDouble / nr_global - 1) * 100}%.2f%% above n_r)")
    // Random distribution (paper Sec. 5.1), as in RyaProtocol: one SecureRandom seed per run.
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
    println(s"\n[RYA 2] Sampled histogram across ${config.numWeavers} Weavers: BETA = $beta, P = $padLocal, " +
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
      // n_w is Binomial(n, 1/w) (random distribution), so every weaver samples the PUBLIC s = P keys
      // (min(P, n_w)), and the local histogram still fits P entries.
      val sampleCount = math.min(padLocal, wKeys.length)
      // 3.1: s = min(P, n_w) keys, then the local histogram of P entries.
      val sample = SampledHistogram.sampleKeys(wKeys, sampleCount, seed ^ wIdx)
      // SAMPLING_METHOD: OHIST without OALIGN (default) or Sort-Count (OSORT + count); OHIST_METHOD applies only when
      // SAMPLING=false.
      val localHist = SampledHistogram.localHistogram(sample, padLocal, samplingMethod)
      metrics.ohistTimeAcc.add(System.nanoTime() - startOHIST)
      Iterator((wIdx, wKeys, localHist))
    }.persist(StorageLevel.MEMORY_AND_DISK_SER)

    // 3.2 exchange. [HIST_PADDING=true] every weaver sends its P entries; [false] only its real entries.
    val locals: Array[Array[Long]] = localRDD.map { case (_, _, h) =>
      if (histPadding) h else h.filter(_ != SampledHistogram.DUMMY)
    }.collect()
    // Driver: relays the w messages to every weaver; it merges nothing.
    val concat: Array[Long] = Array.concat(locals: _*)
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
      // 3.3 Next-Fit (OALLOC's Phase 1 in RyaProtocol). This weaver's real keys per reducer are counted by
      // OALLOCSampling after its OSORT (Alg. 6 L10), so the plan carries n_w only.
      val startFit = System.nanoTime()
      SampledHistogram.requireFits(SampledHistogram.scaledCounts(hHat, beta), numReducers, capacity, alpha)
      val lastKey = SampledHistogram.nextFit(hHat, beta, numReducers, capacity)
      metrics.oallocTimeAcc.add(System.nanoTime() - startFit)
      Iterator((wIdx, lastKey, wKeys.length))
    }.persist(StorageLevel.MEMORY_AND_DISK_SER)

    val plans = planRDD.collect()
    val lastKey = plans(0)._2
    if (!plans.forall(p => java.util.Arrays.equals(p._2, lastKey)))
      throw new IllegalStateException("the weavers computed different last_key arrays from the same h-hat")
    // real_counts(j): the REAL pairs reducer j receives in total, exact (the sum of the weavers' own counts),
    // filled after OALLOC's map stage (Step 3.5) when the reducer job or the check needs it.
    val realCounts = new Array[Int](numReducers)
    val weaverSizes = new Array[Int](numWeavers)
    for (p <- plans) weaverSizes(p._1) = p._3
    localRDD.unpersist(blocking = false)
    localRDD = null
    if (lambdaOn)
      println(s"      [RYA 2] n_r = $nr_global, Next-Fit capacity = n_r; every reducer receives $pairsPerReducer pairs " +
              s"(w * C~(lambda), room for n_r~ = $nrTilde reals)")
    else
      println(s"      [RYA 2] n_r = $nr_global pairs per reducer, Next-Fit capacity = $capacity " +
              s"(n_r minus the reserve for the shuffle deviation and the sampling error)")


    // ===============================================================================================
    // Step 3 (3.4): RYA OALLOC (Balanced Allocation -> Reducers)
    // ===============================================================================================
    println(s"\n[RYA 3] Executing OALLOC distributed across ${config.numWeavers} Weavers...")

    // Every weaver returns its RealCnt with its partitions (Alg. 5); keyed by weaver, so a recomputed task cannot
    // count twice.
    val realCountsAcc = sc.collectionAccumulator[(Int, Array[Int])]("Rya_OALLOC_RealCounts")

    var oallocResultRDD = planRDD.zipPartitions(recordsRDD_Shuffled, preservesPartitioning = true) { (planIter, recordsIter) =>
      if (planIter.hasNext) {
        val (wIdx, wLastKey, wN) = planIter.next()

        // ========================================
        // Record CPU +I/O time for OALLOC of local Weaver
        val startOALLOC = System.nanoTime()

        val (partitions, wRealCounts) = OALLOCSampling.runOALLOC(
          recordsIter,
          wLastKey,
          wN,
          quotaTotal,
          pairQuotaLam,
          config.numReducers,
          config.numWeavers,
          numFields,
          recordBytes,
          wIdx,  // Current Weaver ID
          metrics.oallocInAcc
        )
        realCountsAcc.add((wIdx, wRealCounts))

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
    // Global Median, or CHECK_CORRECTNESS (Sampled Check 5): run OALLOC's map stage first (RyaMapStage; the reducer
    // job reuses its shuffle output, nothing runs twice) so that the master holds real_counts before the reducers
    // start; every other job stays one lazy job.
    val toReducers = oallocResultRDD.partitionBy(new HashPartitioner(config.numReducers))
    if (OALLOC.needsRealCountsEarly(config.jobType, sampling = true, config.checkCorrectness)) {
      val total = OALLOC.realCountsFromOALLOC(sc, toReducers, realCountsAcc, numWeavers, numReducers)
      System.arraycopy(total, 0, realCounts, 0, numReducers)
    }
    val finalReducerRDD = toReducers
      .mapPartitions(_.map(_._2), preservesPartitioning = true)

    // Free Memory
    recordsRDD_Shuffled = null
    planRDD = null
    oallocResultRDD = null

    val diag = SampledDiag(concat, lastKey, nGlobalTotal, numWeavers, padLocal, beta, histPadding,
                           nr_global, capacity, pairsPerReducer, weaverSizes)
    (finalReducerRDD, realCounts, diag)
  }
}
