package Weave

// Spark dependencies
import org.apache.spark.{SparkContext, HashPartitioner}
import org.apache.spark.rdd.RDD
import org.apache.spark.broadcast.Broadcast
// StorageLevel for memory optimization if memory is not enough
import org.apache.spark.storage.StorageLevel

// =================================================================================================
// Weave with the SAMPLED histogram (paper Sec. 3.4, BETA) and the PADDED histogram exchange
// (paper Sec. 3.2 and 3.4). Each is a switch of its own (WeaveConfig):
//
//   SAMPLING=true       each weaver counts a uniform sample of exactly s_w = ceil(BETA * n_w) of the
//                       n_w pairs it received, the counts are scaled by 1/BETA, and the balanced
//                       shuffle fills every reducer to kv_tot pairs (no DELTA, D2).
//   SAMPLING=false      BETA = 1 (WeaveConfig): s_w = n_w, the exact histogram.
//   HIST_PADDING=true   every local histogram leaves its weaver padded to P entries,
//                       P = ceil(BETA * ceil(n/w)) (Sec. 3.4; ceil(n/w) = n_i of Sec. 3.2 when BETA = 1),
//                       and the global histogram sent back to the weavers is padded to w * P entries.
//   HIST_PADDING=false  local and global histograms travel unpadded, exactly as in WeaveProtocol.
//
// WeaveProtocol.runWeave (SAMPLING=false and HIST_PADDING=false) is NOT changed; WeaveJobs calls this
// object only when one of the two switches is on. Steps 1 and 3.5 are copies of WeaveProtocol; Steps 2
// and 3 differ where marked [SAMPLING] or [PADDING]. With SAMPLING=false and HIST_PADDING=false this
// code would compute the same allocation as WeaveProtocol.
//
// Paper -> code
//   Sec. 3.4  "a local histogram over s = beta * n/w random samples"        Step 2, selection sampling
//   Sec. 3.4  "pads each local sampled histogram to ceil(beta * n/w)"        Step 2, padLocalHistogram
//   Sec. 3.2  "the padded histogram is ... broadcasted to all other weavers" Step 2.5 (see D1)
//   Sec. 3.4  "aggregates the sampled histograms ... scales by 1/beta"       Step 2.5, scale
//   Alg. 1 L1 kv_tot <- alpha * n / r                                        Step 3, kvTotTarget
//   Alg. 1 L2-L8 Next-Fit over the keys of h-hat, in key order               Step 3, computeWeaveNextFitStrategy
//   Alg. 1 L9-L14: fill every reducer to kv_tot with fakes                   Step 3, kvQuota and fakes
//   Alg. 1 L15 send real + fake pairs                                        Step 3.5
//
// Deviations (raised with the user, 2026-10-26)
//   D1  Sec. 3.2 has every weaver broadcast its padded histogram to the w-1 others, which merge them.
//       As in WeaveProtocol, the weavers send to the trusted driver, which merges, scales and
//       broadcasts h-hat. With HIST_PADDING=true both directions have a fixed length (P per weaver up,
//       w * P down), the same order as the paper's (w - 1) * P per weaver.
//   D2  No delta (Theorem 3.3's (1 + delta) more traffic; paper default 5%), by the user's decision of
//       2026-10-26. In Alg. 1 the fakes kv_tot - kv_real[j] are computed from h-hat, so a reducer receives
//       kv_tot + (actual - estimated reals) with or without delta: (1 + delta) only added the same
//       delta * kv_tot fakes to every reducer. Next-Fit packs and fills with kv_tot = alpha * n / r, as
//       WeaveProtocol does with DELTA = 0, the value every earlier run used.
//   D3  The paper does not say where a key that no weaver sampled goes. It goes to the reducer that
//       holds the largest sampled key below it (reducer 0 if there is none), i.e. the key ranges of
//       Alg. 1's key order. This keeps globalsort and globalmedian ordered across reducers; the
//       Weave prototype's hash fallback (and WeaveProtocol's) would not. With BETA = 1 it never fires.
//   D4  "s = beta * n/w random samples" is realised as Knuth's selection sampling (Algorithm S):
//       exactly s_w pairs, uniform without replacement. WeaveProtocol (and the Weave prototype) flip a
//       BETA-coin per pair, which gives a Binomial number of samples that a fixed P cannot always hold.
//   D5  Global Median (not a Weave workload) needs the exact real pairs per reducer, which a sampled h-hat
//       does not give. For that job only (BETA < 1) the weavers report them before the shuffle (Step 2.6),
//       the same round as Rya's sampled OALLOC.
// =================================================================================================
object WeaveProtocolSampling {

  // One histogram entry as a fixed-width Long: key in the high 32 bits, count in the low 32 bits.
  // A padding entry is (Int.MaxValue, 0): Int.MaxValue is the dummy key the rest of the code uses.
  @inline private def pack(key: Int, count: Int): Long = (key.toLong << 32) | (count.toLong & 0xFFFFFFFFL)
  @inline private def keyOf(e: Long): Int = (e >>> 32).toInt
  @inline private def countOf(e: Long): Int = e.toInt
  private val PAD_ENTRY: Long = pack(Int.MaxValue, 0)

  /** s = ceil(beta * n), at most n. The PUBLIC sample size of a weaver that received n pairs. */
  @inline private def sampleSize(beta: Double, n: Int): Int = math.min(n, math.ceil(beta * n).toInt)

  /** Pad (key, count) pairs to exactly `len` fixed-width entries. */
  private def padHistogram(hist: scala.collection.Map[Int, Int], len: Int): Array[Long] = {
    require(hist.size <= len, s"histogram with ${hist.size} entries does not fit the public length $len")
    val arr = new Array[Long](len)
    var i = 0
    for ((k, c) <- hist) { arr(i) = pack(k, c); i += 1 }
    while (i < len) { arr(i) = PAD_ENTRY; i += 1 }
    arr
  }

  /**
   * Weaver-side part of Step 2: the local (sampled) histogram of weaver wIdx.
   * [SAMPLING] Sec. 3.4: exactly s_w = ceil(beta * n_w) of this weaver's n_w pairs (D4).
   * A method of the object, not a local def of runWeave: a Spark closure that calls a local def captures
   * the enclosing object, which is not serializable.
   * Timing boundary: TimedIO.pull charges the pull only; the loop counts as phase CPU, as in WeaveProtocol.
   */
  private def localSampledHistogram(wIdx: Int, iter: Iterator[(Int, Array[Byte])], nGlobalTotal: Int, numWeavers: Int,
                                    beta: Double, globalSeed: Long, metrics: WeaveMetrics,
                                    // all n_w keys of this weaver are also kept here when the weavers must
                                    // report their real counts (Global Median with BETA < 1); null otherwise
                                    keysOut: scala.collection.mutable.ArrayBuilder[Int]): scala.collection.mutable.HashMap[Int, Int] = {
    val localHist = scala.collection.mutable.HashMap[Int, Int]()
    val nW = (nGlobalTotal - wIdx + numWeavers - 1) / numWeavers   // PUBLIC: round-robin of Step 1
    val sW = sampleSize(beta, nW)
    val takeAll = sW == nW                                         // BETA = 1: the exact histogram
    val rand = new scala.util.Random(globalSeed ^ wIdx)
    var seen = 0
    var taken = 0
    val iterTimed = TimedIO.pull(iter, metrics.histInAcc, null)
    while (iterTimed.hasNext) {
      val k = iterTimed.next()._1
      if (keysOut != null) keysOut += k
      // Knuth's selection sampling: take this pair with probability (s_w - taken) / (n_w - seen).
      // The decision reads only the PRG and the two counters, never the key.
      if (takeAll || (nW - seen).toDouble * rand.nextDouble() < (sW - taken)) {
        localHist.update(k, localHist.getOrElse(k, 0) + 1)
        taken += 1
      }
      seen += 1
    }
    if (seen != nW || taken != sW)
      throw new IllegalStateException(s"Weaver $wIdx received $seen pairs (expected $nW) and sampled $taken (expected $sW)")
    localHist
  }

  /** [SAMPLING] D3: a key outside h-hat goes to the reducer of the largest sampled key below it (reducer 0 if none). */
  private def reducerOfUnsampledKey(key: Int, beta: Double, sampledKeys: Array[Int], sampledKeyReducer: Array[Int]): Int = {
    if (beta == 1.0)
      throw new IllegalStateException(s"key $key is missing from the exact histogram")
    // key is absent, so binarySearch returns -(insertion point) - 1; the predecessor is insertion point - 1
    val pred = -java.util.Arrays.binarySearch(sampledKeys, key) - 2
    if (pred < 0) 0 else sampledKeyReducer(pred)
  }

  /** What Alg. 1 L1-L8 give a weaver: kv_tot, key -> reducer, kv_real, and the sorted sampled keys for D3. */
  private final case class AllocPlan(kvTot: Int, assignmentMap: scala.collection.Map[Int, Int], kvReal: Array[Int],
                                     sampledKeys: Array[Int], sampledKeyReducer: Array[Int])

  /** h-hat at a weaver: the broadcast map, or [PADDING] the padded broadcast turned back into the map. */
  private def hHatAt(mapBc: Broadcast[Map[Int, Int]], paddedBc: Broadcast[Array[Long]]): scala.collection.Map[Int, Int] =
    if (paddedBc == null) mapBc.value
    else {
      val m = scala.collection.mutable.HashMap[Int, Int]()
      for (e <- paddedBc.value if e != PAD_ENTRY) m.update(keyOf(e), countOf(e))
      m
    }

  /**
   * Alg. 1 L1-L8 on h-hat. L1: kv_tot = ceil(alpha * n / r) (no delta, D2). L2-L8: WeaveProtocol's
   * Next-Fit, unchanged (it raises kv_tot if alpha is too small).
   */
  private def allocationPlan(hHat: scala.collection.Map[Int, Int], alpha: Double, nGlobalTotal: Int,
                             numReducers: Int, beta: Double): AllocPlan = {
    val kvTotTarget = math.ceil(alpha * nGlobalTotal / numReducers).toInt
    val (kvTot, assignmentMap, kvReal) = WeaveProtocol.computeWeaveNextFitStrategy(hHat, numReducers, kvTotTarget)
    // [SAMPLING] keys outside h-hat: the reducer of the largest sampled key below (D3).
    val sampledKeys: Array[Int] =
      if (beta == 1.0) Array.emptyIntArray else { val a = assignmentMap.keys.toArray; java.util.Arrays.sort(a); a }
    AllocPlan(kvTot, assignmentMap, kvReal, sampledKeys, sampledKeys.map(assignmentMap))
  }

  /** The reducer a real pair goes to. The weavers' count round and ALLOC route with this one function. */
  @inline private def reducerOf(key: Int, plan: AllocPlan, beta: Double): Int =
    plan.assignmentMap.getOrElse(key, reducerOfUnsampledKey(key, beta, plan.sampledKeys, plan.sampledKeyReducer))

  // ===============================================================================================
  // Start Weave Protocol (sampled and / or padded histogram)
  // ===============================================================================================
  def runWeave(
      recordsRDD: RDD[(Int, Array[Byte])],
      config: WeaveConfig,
      numFields: Int,
      nGlobalTotal: Int,
      metrics: WeaveMetrics,
      recordBytes: Int   // PUBLIC wire size of every weaver -> reducer pair (FixedLengthText)
  )(implicit sc: SparkContext): (RDD[(Int, Array[Byte])], scala.collection.Map[Int, Int], Array[Int]) = {
    // Returns (reducer input, h-hat, realCounts). realCounts(j) = the real pairs reducer j receives,
    // reported by the weavers; only for Global Median with BETA < 1, null otherwise.

    val numWeavers = config.numWeavers
    val beta = config.beta              // 1.0 when SAMPLING=false (WeaveConfig)
    val histPadding = config.histPadding
    val globalSeed = config.globalSeed
    // Global Median needs the exact real pairs per reducer; with a sampled h-hat only the weavers can count them.
    val reportCounts = beta < 1.0 && config.jobType == "globalmedian"

    // PUBLIC lengths. Step 1 routes the pair with global index g to weaver g mod w, so weaver i
    // receives exactly n_i = ceil((n - i) / w) pairs, at most ceil(n / w).
    val nPerWeaverMax = (nGlobalTotal + numWeavers - 1) / numWeavers
    val padLocal = sampleSize(beta, nPerWeaverMax)          // P
    val padGlobal = padLocal.toLong * numWeavers            // w * P
    require(!histPadding || padGlobal <= Int.MaxValue - 8,
      s"HIST_PADDING: the padded global histogram (w * P = $padGlobal entries) does not fit one array")

    // ===============================================================================================
    // Step 1: Random Shuffle (Mapper -> Weavers)   [copy of WeaveProtocol, unchanged]
    // ===============================================================================================
    // Distributed Equal-Length Uniform Shuffle
    println(s"\n      [WEAVE 1] Executing Distributed Equal-Length Uniform Shuffle across Mappers...")

    // Highly OPTIMIZED low memory overhead for SGX
    var recordsRDD_Shuffled = recordsRDD.zipWithIndex().mapPartitionsWithIndex { (mIdx, iter) =>
      val chunkSize = 100000 // Process 100k records at a time to prevent JVM OOM
      val buffer = new Array[(Int, (Int, Array[Byte]))](chunkSize)
      val rand = new scala.util.Random(42 ^ mIdx)

      // We return a CUSTOM Iterator. Spark will only pull data
      // from this iterator when the final Action (like .count) is called.
      new Iterator[(Int, (Int, Array[Byte]))] {
        var bufferSize = 0 // How many valid items are currently in the buffer
        var bufferPtr = 0  // The pointer to the next item we should emit

        // refill the buffer when it runs empty
        private def loadNextChunk(): Unit = {
          bufferSize = 0
          bufferPtr = 0
          // Pull up to `chunkSize` items from the upstream RDD
          while (iter.hasNext && bufferSize < chunkSize) {
            val tupleWithGlobalIdx = iter.next()
            val tuple = tupleWithGlobalIdx._1 // (Key, Record)
            val globalIdx = tupleWithGlobalIdx._2

            // [ROUND-ROBIN ROUTING]
            // 0 goes to Weaver0, 1 to Weaver1, 2 to Weaver0...
            // We use the strictly global index to guarantee the network traffic matrix
            // is EXACTLY equal in size globally.
            val targetWeaver = (globalIdx % config.numWeavers).toInt

            buffer(bufferSize) = (targetWeaver, tuple)
            bufferSize += 1
          }

          // Local Fisher-Yates shuffle. O(N) complexity
          // Now we have a chunk of data in memory, we randomly swap elements.
          for (i <- bufferSize - 1 to 1 by -1) {
            val j = rand.nextInt(i + 1)
            val temp = buffer(i)
            buffer(i) = buffer(j)
            buffer(j) = temp
          }
        }

        override def hasNext: Boolean = {
          // If we reached the end of our current chunk, try to load the next chunk.
          if (bufferPtr >= bufferSize) loadNextChunk()
          // If after trying to load, we still have items, return true.
          bufferPtr < bufferSize
        }

        // Spark calls next() to actually grab the data tuple.
        override def next(): (Int, (Int, Array[Byte])) = {
          if (!hasNext) throw new NoSuchElementException("End of Iterator")

          // Grab the next shuffled item from our buffer
          val result = buffer(bufferPtr)
          buffer(bufferPtr) = null // Explicitly free reference for GC!
          bufferPtr += 1

          // Return (targetWeaver, (Key, Record))
          result
        }
      }
    }.partitionBy(new org.apache.spark.HashPartitioner(config.numWeavers))
    // partitionBy retains the targetWeaver ID in the tuple. We MUST drop it here so downstream
    // RDD becomes strictly RDD[(Int, Array[Byte])] (Key, fixed-length record).
    // preservesPartitioning=true ensures Spark doesn't accidentally trigger another shuffle.
    .mapPartitions(_.map(_._2), preservesPartitioning = true)
    // Stream it in memory.
    // MUST keep this persist because `recordsRDD_Shuffled` is consumed TWICE (by HIST and ALLOC).
    .persist(StorageLevel.MEMORY_AND_DISK_SER)


    // ===============================================================================================
    // Step 2: WEAVE HISTOGRAM (Weaver Local Histograms)
    // ===============================================================================================
    println(s"\n      [WEAVE 2] Executing Weave Local Histogram distributed across ${config.numWeavers} Weavers & Broadcast result...")

    var rawGlobalHistogram: scala.collection.Map[Int, Int] = null
    // [reportCounts] every weaver's n_w keys, kept from the HIST pass for the count round below (like Rya's
    // sampled local RDD), so the count round does not deserialize the records a second time.
    var keysRDD: RDD[Array[Int]] = null
    var keptKeysParent: RDD[_] = null   // the persisted HIST RDD keysRDD is read from
    if (!histPadding) {
      // [PADDING off] The same exchange as WeaveProtocol: treeAggregate of the local HashMaps.
      val localHistRDD = recordsRDD_Shuffled.mapPartitionsWithIndex { (wIdx, iter) =>
        val startHIST = System.nanoTime()
        val keysB = if (reportCounts) scala.collection.mutable.ArrayBuilder.make[Int]() else null
        val localHist = localSampledHistogram(wIdx, iter, nGlobalTotal, numWeavers, beta, globalSeed, metrics, keysB)
        metrics.histTimeAcc.add(System.nanoTime() - startHIST)
        Iterator((localHist, if (keysB == null) null else keysB.result()))
      }
      if (reportCounts) {
        localHistRDD.persist(StorageLevel.MEMORY_AND_DISK_SER)
        keptKeysParent = localHistRDD
        keysRDD = localHistRDD.map(_._2)
      }
      rawGlobalHistogram = localHistRDD.map(_._1).treeAggregate(scala.collection.mutable.HashMap[Int, Int]())(
        seqOp = (acc, hist) => {
            for ((k, v) <- hist) acc.update(k, acc.getOrElse(k, 0) + v)
            acc
        },
        combOp = (acc1, acc2) => {
            for ((k, v) <- acc2) acc1.update(k, acc1.getOrElse(k, 0) + v)
            acc1
        }
      )
    } else {
      // [PADDING on] Sec. 3.2 / 3.4: every weaver sends exactly P fixed-width entries. collect() and not
      // treeAggregate, whose partial merges would travel at data-dependent lengths.
      val paddedRDD = recordsRDD_Shuffled.mapPartitionsWithIndex { (wIdx, iter) =>
        val startHIST = System.nanoTime()
        val keysB = if (reportCounts) scala.collection.mutable.ArrayBuilder.make[Int]() else null
        val padded = padHistogram(localSampledHistogram(wIdx, iter, nGlobalTotal, numWeavers, beta, globalSeed, metrics, keysB), padLocal)
        metrics.histTimeAcc.add(System.nanoTime() - startHIST)
        Iterator((padded, if (keysB == null) null else keysB.result()))
      }
      if (reportCounts) {
        paddedRDD.persist(StorageLevel.MEMORY_AND_DISK_SER)
        keptKeysParent = paddedRDD
        keysRDD = paddedRDD.map(_._2)
      }
      val paddedLocals: Array[Array[Long]] = paddedRDD.map(_._1).collect()
      // Driver (trusted): merge the w padded histograms, dropping the padding entries.
      val merged = scala.collection.mutable.HashMap[Int, Int]()
      for (arr <- paddedLocals; e <- arr if e != PAD_ENTRY) {
        val k = keyOf(e)
        merged.update(k, merged.getOrElse(k, 0) + countOf(e))
      }
      rawGlobalHistogram = merged
    }

    // ===============================================================================================
    // Step 2.5: Scale by 1/beta and Broadcast the Global Histogram h-hat
    // ===============================================================================================
    // [SAMPLING] Sec. 3.4: "scales the key counts by 1/beta". With BETA = 1 the counts are unchanged.
    val scaledGlobalHistogram: Map[Int, Int] =
      if (beta == 1.0) rawGlobalHistogram.toMap
      else rawGlobalHistogram.map { case (k, v) => k -> math.round(v / beta).toInt }.toMap

    // [PADDING] the global histogram goes back padded to w * P entries, or unpadded as in WeaveProtocol.
    val hHatMapBc: Broadcast[Map[Int, Int]] = if (histPadding) null else sc.broadcast(scaledGlobalHistogram)
    val hHatPaddedBc: Broadcast[Array[Long]] =
      if (histPadding) sc.broadcast(padHistogram(scaledGlobalHistogram, padGlobal.toInt)) else null

    val s0 = sampleSize(beta, nPerWeaverMax)
    println(f"      [WEAVE 2] SAMPLING=${config.sampling}: s_w = ceil(BETA * n_w) = $s0 of n_w = $nPerWeaverMax pairs per weaver " +
            f"(BETA = $beta), ${scaledGlobalHistogram.size} distinct keys in h-hat")
    if (histPadding)
      println(f"      [WEAVE 2] HIST_PADDING=true: local histograms padded to P = $padLocal entries, h-hat to w * P = $padGlobal entries")

    // HIST has materialised recordsRDD_Shuffled. Release the caller's byte cache before ALLOC, as WeaveProtocol does.
    recordsRDD.unpersist(blocking = false)

    // ===============================================================================================
    // Step 2.6 [reportCounts only]: the weavers report their real pairs per reducer (Global Median, BETA < 1)
    // ===============================================================================================
    // Each weaver runs the same Next-Fit as in ALLOC and routes its own keys with the same function, so the
    // counts are exactly what ALLOC will send; r fixed-width Ints per weaver go to the driver, which sums
    // them. The same round as Rya's sampled job 2. Charged to ALLOC, whose Next-Fit and routing it repeats.
    val realCounts: Array[Int] =
      if (!reportCounts) null
      else {
        val numReducers = config.numReducers
        val alpha = config.alpha
        val perWeaver = keysRDD.map { keys =>
          val start = System.nanoTime()
          val plan = allocationPlan(hHatAt(hHatMapBc, hHatPaddedBc), alpha, nGlobalTotal, numReducers, beta)
          val counts = new Array[Int](numReducers)
          var i = 0
          while (i < keys.length) { counts(reducerOf(keys(i), plan, beta)) += 1; i += 1 }
          metrics.allocTimeAcc.add(System.nanoTime() - start)
          counts
        }.collect()
        val sum = new Array[Int](numReducers)
        for (c <- perWeaver; j <- 0 until numReducers) sum(j) += c(j)
        println(s"      [WEAVE 2.6] the weavers report their real pairs per reducer (Global Median): ${sum.mkString("[", ", ", "]")}")
        sum
      }
    if (keptKeysParent != null) keptKeysParent.unpersist(blocking = false)   // the kept keys are no longer needed


    // ===============================================================================================
    // Step 3: WEAVE ALLOC (Balanced Allocation -> Reducers)
    // ===============================================================================================
    println(s"\n[WEAVE 3] Executing Weave Balanced Allocation distributed across ${config.numWeavers} Weavers...")

    // mapPartitionsWithIndex gives the weaver index directly; WeaveProtocol zips with its persisted
    // local-histogram RDD only to obtain it. NOT preservesPartitioning: the output is keyed by reducer,
    // and inheriting recordsRDD_Shuffled's HashPartitioner(w) would let partitionBy below skip the
    // shuffle when r = w (WeaveProtocol's zip has no partitioner, so it always shuffles).
    var allocResultRDD = recordsRDD_Shuffled.mapPartitionsWithIndex({ (wIdx, recordsIter) =>

        // ========================================
        // Record time for Alloc of local Weaver
        val startALLOC = System.nanoTime()

        // 1. Compute Next-Fit: Alg. 1 L1-L8 on h-hat at this weaver (allocationPlan; D2, D3).
        val plan = allocationPlan(hHatAt(hHatMapBc, hHatPaddedBc), config.alpha, nGlobalTotal, config.numReducers, beta)
        val kvReal = plan.kvReal
        // Alg. 1 L1: every reducer is filled to kv_tot pairs (no delta, D2).
        val kvQuota = plan.kvTot

        // Direct allocation using Scala ArrayBuilder
        var reducerRecords = Array.fill(config.numReducers)(scala.collection.mutable.ArrayBuilder.make[Array[Byte]]())
        var reducerKeys = Array.fill(config.numReducers)(scala.collection.mutable.ArrayBuilder.make[Int]())

        // 2. Populate real items
        // Process records directly from the iterator.
        // Timing boundary: TimedIO.pull charges the pull only; the loop below counts as phase CPU.
        val recordsIterTimed = TimedIO.pull(recordsIter, metrics.allocInAcc, null)
        while (recordsIterTimed.hasNext) {
          val tuple = recordsIterTimed.next()
          val key = tuple._1
          val record = tuple._2
          val targetReducer = reducerOf(key, plan, beta)
          reducerRecords(targetReducer) += record
          reducerKeys(targetReducer) += key
        }

        // 3. Populate Dummy items using a shared reference   [as WeaveProtocol, with kvQuota for the quota]
        // The dummy is already in the same fixed-length byte representation as
        // a real input record, matching Rya's OALLOC representation.
        val w_prob = 1.0 / config.numWeavers
        // Seeded random for deterministic coin flips if necessary, or just standard random
        val rand = new scala.util.Random(config.globalSeed ^ wIdx)
        for (r <- 0 until config.numReducers) {
          // Alg. 1 L10: kv_fake[j] = kv_tot - kv_real[j]
          val d_val = math.max(0, kvQuota - kvReal(r)) // Remaining capacity
          for (_ <- 0 until d_val) {
            if (rand.nextDouble() < w_prob) {
              reducerRecords(r) += FixedLengthText.filler(numFields, recordBytes) // Inject Dummy Element for balanced network traffic
              reducerKeys(r) += Int.MaxValue         // the dummy tag the reducer jobs already filter on
            }
          }
        }

        // End Record time for the current Weaver's Alloc (CPU + I/O)
        metrics.allocTimeAcc.add(System.nanoTime() - startALLOC)
        // ========================================

        // Flatten the SoA partitions back to Tuples for Spark   [copy of WeaveProtocol, unchanged]
        val TIMED_CHUNK = 65536
        reducerRecords.indices.iterator.flatMap { rIdx =>
          val recordsArr = reducerRecords(rIdx).result()
          val size = recordsArr.length
          val keysArr = reducerKeys(rIdx).result()
          reducerKeys(rIdx).clear()
          reducerKeys(rIdx) = null

          // Free Memory
          reducerRecords(rIdx).clear()
          reducerRecords(rIdx) = null

          // (ReducerID, (key, FixedLengthText bytes)); no String -> bytes conversion
          // remains inside the allocator.
          (0 until size by TIMED_CHUNK).iterator.flatMap { off =>
            val tOut = System.nanoTime()
            val len = math.min(TIMED_CHUNK, size - off)
            val buf = new Array[(Int, (Int, Array[Byte]))](len)
            var i = 0
            while (i < len) { buf(i) = (rIdx, (keysArr(off + i), recordsArr(off + i))); i += 1 }
            val dOut = System.nanoTime() - tOut
            metrics.allocTimeAcc.add(dOut)   // part of the phase total
            metrics.allocOutAcc.add(dOut)    // and separately attributed to output build
            buf.iterator
          }
        }
    })


    // ===============================================================================================
    // Step 3.5: Final Distribution via Spark (Merge Reducer Inputs)   [copy of WeaveProtocol, unchanged]
    // ===============================================================================================
    println("\n      [WEAVE 3.5] Distributing Records to Final Reducers via Spark...")
    val finalReducerRDD = allocResultRDD.partitionBy(new HashPartitioner(config.numReducers))
      .mapPartitions(_.map(_._2), preservesPartitioning = true)

    // Free Memory
    recordsRDD_Shuffled = null
    allocResultRDD = null

    // Back to WeaveJobs for Reducer-Side computation.
    (finalReducerRDD, scaledGlobalHistogram, realCounts)
  }
}
