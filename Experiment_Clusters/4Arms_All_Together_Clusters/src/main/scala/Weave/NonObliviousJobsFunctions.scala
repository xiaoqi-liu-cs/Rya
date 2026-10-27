package Weave

// JavaConverters to seamlessly chain Java ArrayLists as Scala Iterators
import scala.collection.JavaConverters._
// Spark dependencies
import org.apache.spark.rdd.RDD
import org.apache.spark.SparkContext
import org.apache.spark.broadcast.Broadcast
// StorageLevel for memory optimization
import org.apache.spark.storage.StorageLevel

// Contains all Non-Oblivious Reducer-Side specific MapReduce jobs adapted for Weave
object NonObliviousJobsFunctions {

  // ===============================================================================================
  // Dispatcher to execute Reducer Job and return (RDD[Tuple], Array[Tuple])
  // ===============================================================================================
  def runReducerJob(
      jobType: String,
      finalReducerRDD: RDD[(Int, Array[Byte])],
      metrics: WeaveMetrics,
      numReducers: Int,
      docIDColumnIndex: Int,
      numFields: Int,
      nGlobalTotal: Int,
      globalHistogram: scala.collection.Map[Int, Int],
      alpha: Double,
      delta: Double,
      numUniqueKeys: Int,
      beta: Double,
      // PUBLIC FixedLengthText width; Global Median pads its per-reducer slot to it.
      recordBytes: Int,
      // SAMPLING: the exact real pairs per reducer, reported by the weavers before the
      // shuffle when the histogram is a sample (WeaveProtocolSampling); null otherwise. Global Median only.
      realCounts: Array[Int] = null
  )(implicit sc: SparkContext): (RDD[_], RDD[(Int, Array[String])], Array[(Int, Array[String])]) = {
    // Every job returns (as in Rya's JobsFunctions)
    //   _1  the RDD the run triggers and times,
    //   _2  the same result as (key, record), for printing, checking and saving; decoded lazily where
    //       _1 still holds FixedLengthText bytes, so only the untimed steps build Array[String]s,
    //   _3  results the driver computed itself.
    def decoded(rdd: RDD[(Int, Array[Byte])]): RDD[(Int, Array[String])] = rdd.mapValues(FixedLengthText.decode)
    jobType.toLowerCase match {
    
      case "histogram" =>
        if (beta == 1.0) {
          // With BETA = 1 the HIST phase already holds the exact global histogram, as Rya's OHIST does.
          // Answer from it on the driver and return an empty RDD, so ALLOC and the reducers never run.
          val collectedArr = runHistogramFromHIST(globalHistogram, metrics, numReducers)
          val empty = sc.emptyRDD[(Int, Array[String])]
          (empty, empty, collectedArr)
        } else {
          // A sampled histogram (BETA < 1) is only an estimate, so the counts must come from the reducers.
          val jobResultRDD = runHistogram(finalReducerRDD, metrics)
          (jobResultRDD, jobResultRDD, Array.empty[(Int, Array[String])])
        }
    
      // Exact histogram for an unknown k - SAMPLING forced, every record shipped as
      // (key, 1), and the reducers count, as the BETA < 1 histogram does.
      case WeaveConfig.HISTOGRAM_K_N =>
        val jobResultRDD = runHistogram(finalReducerRDD, metrics)
        (jobResultRDD, jobResultRDD, Array.empty[(Int, Array[String])])

      case "globalsort" =>
        val sorted = runGlobalSort(finalReducerRDD, metrics, numReducers)
        // Since Weave Next-Fit assigns smaller keys to smaller Reducer IDs, the collected array 
        // is NATURALLY globally sorted (If beta = 1!!). No driver-side merge is mathematically needed.
        (sorted, decoded(sorted), Array.empty[(Int, Array[String])])

      // "median" is kept as the legacy spelling of the per-key job, which is what it has always run.
      case "median" | "perkeymedian" =>
        val kBound = if (publicKeyBound > 0) publicKeyBound else if (numUniqueKeys > 0) numUniqueKeys else Int.MaxValue
        val jobResultRDD = runPerKeyMedian(finalReducerRDD, metrics, numFields, kBound)
        (jobResultRDD, jobResultRDD, Array.empty[(Int, Array[String])])

      case "globalmedian" =>
        // One result for the whole dataset, assembled on the driver, so it is reported the same way
        // the BETA = 1 histogram job is: no distributed result RDD, only the collected array.
        val collectedArr = runGlobalMedian(finalReducerRDD, metrics, numReducers, nGlobalTotal,
                                           globalHistogram, alpha, delta, beta, numFields, recordBytes,
                                           realCounts)
        val empty = sc.emptyRDD[(Int, Array[String])]
        (empty, empty, collectedArr)

      case "invertedindex" =>
        val jobResultRDD = runInvertedIndex(finalReducerRDD, metrics, docIDColumnIndex, numFields)
        (jobResultRDD, jobResultRDD, Array.empty[(Int, Array[String])])

      case "pagerank" =>
        val numIter = sys.props.getOrElse("PR_ITER", "10").toInt
        println(s"[PageRank] Executing $numIter Broadcast-Iterations...")
        // PageRank runs one action per iteration; without a cached parent each one re-reads the last shuffle.
        if (finalReducerRDD.getStorageLevel == StorageLevel.NONE) {
          finalReducerRDD.persist(StorageLevel.MEMORY_AND_DISK_SER)
        }
        val (jobResultRDD, collectedArr) = runPageRankFull(finalReducerRDD, metrics, numIter, numFields, numReducers)
        (jobResultRDD, jobResultRDD, collectedArr)

      case "" | "none" =>
        println(Console.YELLOW + s"Job Type is empty. Skipping Reducer-Side Job!" + Console.RESET)
        // The final arrival is real work: drained under the same column a real reducer job uses.
        val drainedRDD = finalReducerRDD.mapPartitions(
          it => TimedIO.drain(it, metrics.reducerInAcc, metrics.reducerJobTimeAcc),
          preservesPartitioning = true)
        (drainedRDD, decoded(drainedRDD), Array.empty[(Int, Array[String])])

      case _ =>
        println(Console.RED + s"Unknown Job Type: $jobType. Skip Reducer-Side Job!" + Console.RESET)
        (finalReducerRDD, decoded(finalReducerRDD), Array.empty[(Int, Array[String])])
    }
  }

  // Emits the n slots of a reducer job in fixed chunks as Spark pulls them, instead of first building a
  // second n-element array of tuples next to the job's own arrays (the same as Rya). Building a chunk is
  // charged to the job's output time and to its total, what the full array used to be charged.
  private final val EMIT_CHUNK = 65536
  private def emitInChunks[V](n: Int, metrics: WeaveMetrics)(slot: Int => (Int, V)): Iterator[(Int, V)] =
    (0 until n by EMIT_CHUNK).iterator.flatMap { off =>
      val t = System.nanoTime()
      val len = math.min(EMIT_CHUNK, n - off)
      val buf = new Array[(Int, V)](len)
      var i = 0
      while (i < len) { buf(i) = slot(off + i); i += 1 }
      val dt = System.nanoTime() - t
      metrics.reducerOutAcc.add(dt)
      metrics.reducerJobTimeAcc.add(dt)
      buf.iterator
    }

  // ===============================================================================================
  // Job: Histogram from the HIST phase (BETA = 1), the counterpart of Rya's runHistogram.
  // The reducers compute nothing: the driver turns the exact global histogram into result rows.
  // ===============================================================================================
  def runHistogramFromHIST(globalHistogram: scala.collection.Map[Int, Int], metrics: WeaveMetrics, numReducers: Int): Array[(Int, Array[String])] = {
    // Capture Driver execution time
    val startDriver = System.nanoTime()
    val histData = new Array[(Int, Array[String])](globalHistogram.size)
    var i = 0
    for ((key, count) <- globalHistogram) {
      histData(i) = (key, Array(key.toString, count.toString))
      i += 1
    }
    // Record Driver execution time
    metrics.reducerJobTimeAcc.add((System.nanoTime() - startDriver) * numReducers)
    histData
  }

  // ===============================================================================================
  // Master-side merge of the reducers' histogram rows. It runs in the save step, outside the measured
  // region, which is where median's master-side assembly runs too. Dummy rows are dropped and the
  // counts are summed per key, which also guards against a key split across reducers by accident.
  // ===============================================================================================
  def mergeHistogram(collectedRaw: Array[(Int, Array[String])]): Array[(Int, Array[String])] = {
    val globalCounts = scala.collection.mutable.HashMap[Int, Int]().withDefaultValue(0)
    for (tuple <- collectedRaw) {
      if (tuple._1 != Int.MaxValue) { // Only process Reals
        globalCounts(tuple._1) += tuple._2(1).toInt
      }
    }
    globalCounts.toArray.sortBy(_._1).map { case (k, v) => (k, Array(k.toString, v.toString)) }
  }

  // ===============================================================================================
  // Job: Histogram
  // ===============================================================================================
  def runHistogram(shuffledRDD: RDD[(Int, Array[Byte])], metrics: WeaveMetrics)(implicit sc: SparkContext): RDD[(Int, Array[String])] = {
    shuffledRDD.mapPartitions { iter =>
      // Start tracking Reducer Job CPU time
      val start = System.nanoTime()
      
      var n = 0
      // Use the integer Key (`tuple._1`)
      val countsMap = scala.collection.mutable.HashMap[Int, Int]().withDefaultValue(0)
      
      // Timing boundary: TimedIO.pull charges the pull only; the loop below counts as phase CPU.
      val iterTimed = TimedIO.pull(iter, metrics.reducerInAcc, null)
      while (iterTimed.hasNext) {
        val record = iterTimed.next()
        n += 1
        // Only Reals are counted. Dummies are ignored here. Use Int.MaxValue to filter Dummies!
        if (record._1 != Int.MaxValue) {
           countsMap(record._1) += 1
        }
      }
      
      val tOut = System.nanoTime()
      val resultArr = new Array[(Int, Array[String])](n)
      var writeIdx = 0
      
      // Volume Pattern Protection
      // We MUST return exactly 'n' records. If we compressed 100 duplicate keys into 1 record,
      // we must pad 99 extra Dummies to mask the exact compression ratio from the adversary!
      for ((key, count) <- countsMap) {
        resultArr(writeIdx) = (key, Array(key.toString, count.toString))
        writeIdx += 1
      }
      countsMap.clear()
      
      // Pad ALL remaining slots up to 'n' with Dummies!
      val dummyRecordTemplate = Array("DUMMY", "DUMMY")
      val paddingNeeded = n - writeIdx
      for (_ <- 0 until paddingNeeded) {
        // Int.MaxValue is used historically in Weave's Histogram dummies
        resultArr(writeIdx) = (Int.MaxValue, dummyRecordTemplate)
        writeIdx += 1
      }
      
      // End tracking Reducer Job CPU time
      metrics.reducerOutAcc.add(System.nanoTime() - tOut)
      metrics.reducerJobTimeAcc.add(System.nanoTime() - start)
      resultArr.iterator
    }
  }
  
  // ===============================================================================================
  // Job: Global Sort (Non-Oblivious Native Fast Sort) (Make Sure beta=1 in this case!!)
  // Weave's Balanced-Shuffle inherently assigns keys to reducers in a sorted manner 
  // (because of the sorted keys traversal from Next-Fit Strategy).
  // Therefore, we only need to remove dummies and locally sort within each partition.
  // ===============================================================================================
  def runGlobalSort(shuffledRDD: RDD[(Int, Array[Byte])], metrics: WeaveMetrics, numReducers: Int)(implicit sc: SparkContext): RDD[(Int, Array[Byte])] = {
    shuffledRDD.mapPartitions { iter =>
      // Start tracking Reducer Job CPU time
      val start = System.nanoTime() 
      
      // Struct of Arrays (SoA) Initialization:
      // We separate the Integer keys and String arrays into parallel primitive builders.
      var keysBuilder = scala.collection.mutable.ArrayBuilder.make[Int]()
      // The records stay FixedLengthText bytes: the sort moves references and never reads a record.
      var recordsBuilder = scala.collection.mutable.ArrayBuilder.make[Array[Byte]]()
      // Dummies are temporarily segregated
      // In Weave, memory access patterns inside the executor are considered safe. 
      // We only need to protect the final network/disk I/O volume.
      var dummiesBuilder = scala.collection.mutable.ArrayBuilder.make[(Int, Array[Byte])]()
      
      // Stream through the partition and rigidly classify Reals vs. Dummies.
      // Timing boundary: TimedIO.pull charges the pull only; the loop below counts as phase CPU.
      val iterTimed = TimedIO.pull(iter, metrics.reducerInAcc, null)
      while (iterTimed.hasNext) {
        val record = iterTimed.next()
        if (record._1 != Int.MaxValue) { // It is a Real record
            keysBuilder += record._1
            recordsBuilder += record._2
        } else { // It is a Dummy record
            dummiesBuilder += record
        }
      }
      
      // Materialize the builders into raw, contiguous memory arrays.
      val keys = keysBuilder.result()
      val records = recordsBuilder.result()
      val dummiesArr = dummiesBuilder.result()
      // Free Memory
      keysBuilder.clear(); recordsBuilder.clear(); dummiesBuilder.clear()
      keysBuilder = null; recordsBuilder = null; dummiesBuilder = null
      
      // In-Place Parallel QuickSort for SoA:
      // This function sorts the 'keys' array and identically mirrors every swap 
      // in the 'records' array. It completely avoids Scala's implicit Ordering overhead.
      class ParallelSorter {
          def sort(left: Int, right: Int): Unit = {
            if (left < right) {
              val pivot = keys(left + (right - left) / 2)
              var i = left
              var j = right
              while (i <= j) {
                while (keys(i) < pivot) i += 1
                while (keys(j) > pivot) j -= 1
                if (i <= j) {
                  // Swap both the Key and the Record simultaneously
                  val tempK = keys(i); keys(i) = keys(j); keys(j) = tempK
                  val tempR = records(i); records(i) = records(j); records(j) = tempR
                  i += 1
                  j -= 1
                }
              }
              if (left < j) sort(left, j)
              if (i < right) sort(i, right)
            }
          }
      }
      
      // Execute the native sort strictly on the real data bounds.
      if (keys.length > 1) {
          new ParallelSorter().sort(0, keys.length - 1)
      }

      // VOLUME PATTERN PROTECTION:
      // We sum the exact length of Reals and Dummies to reconstruct the original partition size.
      // The adversary observing the output will see identical data volumes across all reducers.
      val totalSize = keys.length + dummiesArr.length
      metrics.reducerJobTimeAcc.add(System.nanoTime() - start)
      // Reals first, newly sorted, then the dummies at the tail
      val nReal = keys.length
      emitInChunks(totalSize, metrics) { i =>
        if (i < nReal) { val r = records(i); records(i) = null; (keys(i), r) }
        else { val d = dummiesArr(i - nReal); dummiesArr(i - nReal) = null; d }
      }
    }
  }
  /**
   * NUM_UNIQUE_KEYS: the size of the key universe. PUBLIC schema information, supplied by the
   * analyst exactly like ALPHA is, and printed with the run configuration.
   *
   * It bounds how many distinct keys a reducer can own, which is what lets the per-key median emit
   * a SHORT output (min(NUM_UNIQUE_KEYS, n) slots) instead of one slot per input record. It must
   * not be derived from a sampled histogram: Weave's histogram is built from a beta-sample, so its
   * size is a function of the data and using it here would leak. 0 disables the optimisation and
   * falls back to emitting n slots.
   */
  def publicKeyBound: Int =
    try math.max(0, sys.props.getOrElse("NUM_UNIQUE_KEYS", "0").toInt) catch { case _: NumberFormatException => 0 }

  def valueColumnIndex: Int =
    try sys.props.getOrElse("VALUE_COLUMN_INDEX", "1").toInt catch { case _: NumberFormatException => 1 }


  /**
   * VALUE_STRING: the ONLY switch the median job needs. false = the value column is a number and
   * ord() encodes it; true = the value column is text and is compared as text.
   */
  def valueString: Boolean = sys.props.getOrElse("VALUE_STRING", "false").trim.toLowerCase == "true"

  /** Bias that puts negative values below positive ones inside the unsigned 31-bit ord field. */
  final val ORD_BIAS = 1L << 30
  private final val ORD_MAX = (1L << 31) - 1L

  /** Fixed numeric resolution: two decimal places, so there is no scale left to configure. */
  private final val ORD_SCALE = 2

  /**
   * ord(v) = v * 10^2 + 2^30, the same order-preserving encoding Rya packs into its sort key.
   * Parsed digit by digit: toInt cannot read "8.4" and toDouble would put binary rounding inside an
   * order that has to be exact. A field that is not a number encodes as ord(0) and the correctness
   * check reports it.
   */
  def ordValue(s: String): Long = {
    val len = s.length
    var i = 0
    while (i < len && s.charAt(i) == ' ') i += 1
    var neg = false
    if (i < len && (s.charAt(i) == '-' || s.charAt(i) == '+')) { neg = s.charAt(i) == '-'; i += 1 }
    var mant = 0L
    var frac = -1
    var ok = false
    var stop = false
    while (i < len && !stop) {
      val c = s.charAt(i)
      if (c >= '0' && c <= '9') {
        ok = true
        if (frac < 0) mant = mant * 10L + (c - '0')
        else if (frac < ORD_SCALE) { mant = mant * 10L + (c - '0'); frac += 1 }
      } else if (c == '.' && frac < 0) {
        frac = 0
      } else if (c == ' ') {
        stop = true
      } else {
        ok = false; stop = true
      }
      i += 1
    }
    if (!ok) return ORD_BIAS
    var f = if (frac < 0) 0 else frac
    while (f < ORD_SCALE) { mant *= 10L; f += 1 }
    val o = (if (neg) -mant else mant) + ORD_BIAS
    if (o < 0L) 0L else if (o > ORD_MAX) ORD_MAX else o
  }

  /** true when ord() would leave the 31-bit field; only the correctness check calls this. */
  def ordOutOfRange(s: String): Boolean = {
    val d = try java.lang.Double.parseDouble(s.trim) catch { case _: Throwable => return false }
    val scaled = d * 100.0 + ORD_BIAS.toDouble
    scaled < 0.0 || scaled > ORD_MAX.toDouble
  }

  /**
   * The record whose value has rank floor((m-1)/2) among the group's m values: the lower median,
   * the same definition and the same value domain as Rya's oblivious median.
   *
   * Numeric: one Array[Long] holding (ord << 32) | index, sorted by java.util.Arrays.sort, which is
   * a primitive dual-pivot sort. No boxing, no comparator object, no generic element type; the low
   * 32 bits keep the sort stable, so ties resolve by arrival order.
   * String: one Array[String] of the blank-padded values, sorted by java.util.Arrays.sort, which
   * uses String.compareTo. This arm is NOT oblivious, so compareTo's early exit costs nothing here;
   * Rya cannot use it, because the number of characters it reads would reveal where two values
   * first differ.
   */
  def medianRecordOf(rows: scala.collection.mutable.ArrayBuffer[Array[Byte]], valueCol: Int,
                     useString: Boolean): Array[Byte] = {
    val m = rows.length
    val mid = (m - 1) / 2
    if (useString) {
      val vals = new Array[String](m)
      var i = 0
      while (i < m) { vals(i) = FixedLengthText.field(rows(i), valueCol); i += 1 }
      val sorted = vals.clone()
      java.util.Arrays.sort(sorted.asInstanceOf[Array[Object]])   // String.compareTo
      val target = sorted(mid)
      i = 0
      while (i < m) { if (vals(i) == target) return rows(i); i += 1 }
      rows(mid)
    } else {
      val packed = new Array[Long](m)
      var i = 0
      while (i < m) {
        packed(i) = (ordValue(FixedLengthText.field(rows(i), valueCol)) << 32) | i.toLong
        i += 1
      }
      java.util.Arrays.sort(packed)
      rows((packed(mid) & 0xFFFFFFFFL).toInt)
    }
  }

  // ===============================================================================================
  // Job: Per-Key Median
  // Weave is not doubly oblivious inside the reducer, so the grouping is an ordinary hash group-by.
  // What IS preserved is the property Weave itself claims: the reducer's output volume is a public
  // constant, min(numUniqueKeys, n), so the number of distinct keys it owns is not visible in the
  // network volume. That is the same public length Rya emits.
  // ===============================================================================================
  def runPerKeyMedian(
      shuffledRDD: RDD[(Int, Array[Byte])],
      metrics: WeaveMetrics,
      numFields: Int,
      numUniqueKeys: Int
  )(implicit sc: SparkContext): RDD[(Int, Array[String])] = {
    val valueCol = valueColumnIndex
    val useString = valueString

    shuffledRDD.mapPartitions { iter =>
      val start = System.nanoTime()

      var n = 0
      val groups = scala.collection.mutable.HashMap[Int, scala.collection.mutable.ArrayBuffer[Array[Byte]]]()
      // Timing boundary: TimedIO.pull charges the pull only; the loop below counts as phase CPU.
      val iterTimed = TimedIO.pull(iter, metrics.reducerInAcc, null)
      while (iterTimed.hasNext) {
        val record = iterTimed.next()
        n += 1
        if (record._1 != Int.MaxValue)
          groups.getOrElseUpdate(record._1, scala.collection.mutable.ArrayBuffer.empty[Array[Byte]]) += record._2
      }

      val outLen = math.min(numUniqueKeys, math.max(n, groups.size))
      val keysOut = new Array[Int](outLen)
      val medianOut = new Array[Array[Byte]](outLen)
      var w = 0
      for ((key, rows) <- groups if w < outLen) {
        // The value column is read out of each record's bytes once, then the rows are ordered by it.
        keysOut(w) = key
        medianOut(w) = medianRecordOf(rows, valueCol, useString)
        w += 1
      }
      groups.clear()

      val tOut = System.nanoTime()
      val result = new Array[(Int, Array[String])](outLen)
      var z = 0
      while (z < w) { result(z) = (keysOut(z), FixedLengthText.decode(medianOut(z))); z += 1 }

      // Volume Pattern Protection: pad to the public length.
      val dummyTemplate = Array.fill(numFields)("DUMMY")
      while (w < outLen) { result(w) = (Int.MaxValue, dummyTemplate); w += 1 }

      metrics.reducerOutAcc.add(System.nanoTime() - tOut)
      metrics.reducerJobTimeAcc.add(System.nanoTime() - start)
      result.iterator
    }
  }

  // ===============================================================================================
  // Job: Global Median
  //
  //   ONE result for the whole dataset: the <key, record> pair at the exact midpoint of the globally
  //   sorted data. The value column plays no part - the order is the key order the global sort
  //   already produces - so this job has no numeric / text value handling.
  //
  // 1. Global Sort:   the reducers run runGlobalSort above. Weave Next-Fit assigns smaller keys to
  //                   smaller reducer IDs, so reducer j holds the j-th contiguous key range and its
  //                   reals sit in front of its dummies in the emitted order.
  // 2. Target Index:  the driver replays the SAME Next-Fit on the global histogram to obtain
  //                   C_global, the per-reducer real count, and from it the target reducer r_target
  //                   and the local index i_target. BETA must be 1 for C_global to be exact, which
  //                   is already required for globalsort and the per-key median.
  // 3. Linear Scan:   every reducer drains its WHOLE partition and emits exactly one pair of exactly
  //                   recordBytes bytes. Weave is not memory oblivious, so the target reducer may
  //                   branch locally; what it must not do is stop reading early, because a short
  //                   read closes the Netty stream and shows the adversary which reducer answered.
  // 4. Collect:       the driver reads the median out of slot r_target.
  //
  // Communication obliviousness: every reducer reads its whole input and sends exactly one pair of
  // the same public width, so neither the traffic matrix nor the volume depends on the data.
  // ===============================================================================================
  def runGlobalMedian(
      shuffledRDD: RDD[(Int, Array[Byte])],
      metrics: WeaveMetrics,
      numReducers: Int,
      nGlobalTotal: Int,
      globalHistogram: scala.collection.Map[Int, Int],
      alpha: Double,
      delta: Double,
      beta: Double,
      numFields: Int,
      recordBytes: Int,
      realCounts: Array[Int]   // SAMPLING: weaver-reported exact counts, or null
  )(implicit sc: SparkContext): Array[(Int, Array[String])] = {
    // With BETA < 1 (SAMPLING=true) the replay of Next-Fit on h-hat gives only ESTIMATED per-reducer real
    // counts, and keys outside the sample are routed by key range (WeaveProtocolSampling, D3). The weavers
    // therefore count their own real pairs per reducer before the shuffle and report them (r fixed-width
    // Ints each, summed on the driver), the same round as Rya's sampled OALLOC.
    val sampled = beta != 1.0
    if (sampled) {
      require(realCounts != null, "Global Median with BETA < 1 needs the weavers' real counts")
      println(f"      [Global Median] BETA=$beta%.4f: target index from the weavers' exact real counts, not from the sampled histogram.")
    }

    // --- 1. Global Sort ------------------------------------------------------------------------
    val sortedRDD = runGlobalSort(shuffledRDD, metrics, numReducers)

    // --- 2. Target Index, on the trusted driver ------------------------------------------------
    val startDriver = System.nanoTime()
    val cGlobalLoads: Array[Int] =
      if (sampled) realCounts
      else {
        val nrGlobalTarget = math.ceil((1.0 + delta) * alpha * nGlobalTotal / numReducers).toInt
        WeaveProtocol.computeWeaveNextFitStrategy(globalHistogram, numReducers, nrGlobalTarget)._3
      }
    var totalReals = 0L
    var j = 0
    while (j < numReducers) { totalReals += cGlobalLoads(j).toLong; j += 1 }
    if (totalReals == 0L) {
      metrics.reducerJobTimeAcc.add((System.nanoTime() - startDriver) * numReducers)
      println(Console.YELLOW + "      [Global Median] no real records; nothing to report." + Console.RESET)
      return Array.empty[(Int, Array[String])]
    }
    val midIndex = totalReals / 2L
    var targetReducer = -1
    var targetLocalIndex = -1
    var accumulated = 0L
    j = 0
    while (j < numReducers && targetReducer < 0) {
      if (accumulated + cGlobalLoads(j) > midIndex) {
        targetReducer = j
        targetLocalIndex = (midIndex - accumulated).toInt
      } else {
        accumulated += cGlobalLoads(j)
      }
      j += 1
    }
    val driverTime = System.nanoTime() - startDriver
    println(s"      [Global Median] N_real=$totalReals, midIndex=$midIndex -> reducer $targetReducer, local index $targetLocalIndex")

    // --- 3. Linear Scan on every reducer, one fixed-width pair out --------------------------------
    val rTarget = targetReducer
    val iTarget = targetLocalIndex
    val medianSlots = sortedRDD.mapPartitionsWithIndex { (partIdx, iter) =>
      val start = System.nanoTime()
      // The sort upstream already charged its own arrival and CPU. Measure what pulling from it
      // costs here and subtract it, so this region reports the scan and nothing else.
      val upstream = TimedIO.pull(iter, null, null)
      var outKey = Int.MaxValue
      var outRec = FixedLengthText.filler(numFields, recordBytes)
      var idx = 0
      // EVERY partition drains its whole input, target or not: a short read would close the stream
      // early and make the target reducer visible to a network adversary.
      while (upstream.hasNext) {
        val tuple = upstream.next()
        if (partIdx == rTarget && idx == iTarget) {
          outKey = tuple._1
          outRec = tuple._2
        }
        idx += 1
      }
      metrics.reducerJobTimeAcc.add(System.nanoTime() - start - upstream.nanos)
      emitInChunks(1, metrics) { _ => (outKey, outRec) }
    }.collect()

    // --- 4. Collect Result -----------------------------------------------------------------------
    val slot = medianSlots(rTarget)
    val medianRecord = (slot._1, FixedLengthText.decode(slot._2))
    println(Console.GREEN + s"     >>> GLOBAL MEDIAN RECORD: ${medianRecord._2.mkString(",")}" + Console.RESET)

    metrics.reducerJobTimeAcc.add(driverTime * numReducers)
    Array(medianRecord)
  }

  // ===============================================================================================
  // Job: Inverted Index (per key)
  // The FLAT stream of <Word, DocID> pairs, grouped by word: a word's postings form one contiguous
  // run and the master cuts the stream where the word changes. Each posting is shipped exactly
  // once, which is volume-optimal; a fixed-width per-word record would multiply the payload by the
  // width. The reducer emits exactly n slots so the volume does not depend on the data.
  // ===============================================================================================
  def runInvertedIndex(shuffledRDD: RDD[(Int, Array[Byte])], metrics: WeaveMetrics, docIDColumnIndex: Int, numFields: Int)(implicit sc: SparkContext): RDD[(Int, Array[String])] = {
    shuffledRDD.mapPartitions { iter =>
      val start = System.nanoTime()

      var n = 0
      val pairs = scala.collection.mutable.ArrayBuffer.empty[(Int, String)]
      // Timing boundary: TimedIO.pull charges the pull only; the loop below counts as phase CPU.
      val iterTimed = TimedIO.pull(iter, metrics.reducerInAcc, null)
      while (iterTimed.hasNext) {
        val record = iterTimed.next()
        n += 1
        if (record._1 != Int.MaxValue) {
          val docId = FixedLengthText.field(record._2, docIDColumnIndex)
          pairs += ((record._1, docId))
        }
      }

      val sorted = pairs.sortBy(_._1)
      pairs.clear()
      metrics.reducerJobTimeAcc.add(System.nanoTime() - start)
      val dummyRecord = Array("DUMMY")
      emitInChunks(n, metrics) { w =>
        if (w < sorted.length) (sorted(w)._1, Array(sorted(w)._2)) else (Int.MaxValue, dummyRecord)
      }
    }
  }

  // ===============================================================================================
  // Job: PageRank (One Iteration step) (Non-Oblivious Map Join)
  // WeaveShuffle to build Graph -> Iterative Broadcast of Ranks.
  // ===============================================================================================
  def runPageRankIteration(
      localGraphRDD: RDD[(Int, Array[Byte])], 
      broadcastRanks: Broadcast[scala.collection.mutable.HashMap[Int, Double]],
      metrics: WeaveMetrics,
      isFirstIter: Boolean
  )(implicit sc: SparkContext): Array[(Array[Double], Array[String])] = {

    localGraphRDD.mapPartitions { iter =>
      // Start tracking Reducer Job CPU time
      val start = System.nanoTime()
      // Timing boundary: TimedIO.pull charges the pull only; the loop below counts as phase CPU.
      val iterTimed = TimedIO.pull(iter, metrics.reducerInAcc, null)
      
      // Retrieve the broadcasted PageRank values from the Driver.
      // This map contains (NodeID -> Current Iteration Rank / OutDegree).
      val ranksMap = broadcastRanks.value
      
      // Streaming read to avoid .toArray which will easily cause OOM
      // ArrayBuilder.make[Double] prevents massive JVM primitive boxing (Double -> java.lang.Double Object),
      // dramatically reducing memory fragmentation and GC pauses in TEE.
      val cList = scala.collection.mutable.ArrayBuilder.make[Double]()
      val tList = scala.collection.mutable.ArrayBuilder.make[String]()
      
      while(iterTimed.hasNext) {
        val record = iterTimed.next()
        if (record._1 != Int.MaxValue) { // Real
          cList += (ranksMap.getOrElse(record._1, 0.0))
          if (isFirstIter) tList += FixedLengthText.field(record._2, 1)
        } else { // Dummy filler for Volume Pattern Protection
          cList += (0.0)
          if (isFirstIter) tList += ("DUMMY")
        }
      }
      
      // Directly extract the primitive array
      val contribs = cList.result()
      // Only allocate and network-transfer the heavy String array in Iteration 1
      val targetStrs = if (isFirstIter) tList.result() else Array.empty[String]
      
      cList.clear(); tList.clear()
      
      // End tracking Reducer Job CPU time
      metrics.reducerJobTimeAcc.add(System.nanoTime() - start)
      Iterator((contribs, targetStrs))
    }.collect()
  }

  // ===============================================================================================
  // Job: PageRank Full (Driver Management)
  // ===============================================================================================
  def runPageRankFull(
      shuffledRDD: RDD[(Int, Array[Byte])], 
      metrics: WeaveMetrics, 
      numIter: Int, 
      numFields: Int, 
      numReducers: Int
  )(implicit sc: SparkContext): (RDD[(Int, Array[String])], Array[(Int, Array[String])]) = {
    
    // === [PAGE RANK LOGIC 0] ===
    // We extract the source & target from RDD[(Int, (Int, Array[String]))] for each Reducer
    // We use standard Java ArrayBuilder. Because OALLOC ensures EVERY partition has exactly `n_r` records,
    // the ArrayBuilder in every TEE will execute the EXACT same number of insertions and trigger the EXACT same capacity expansions.
    var compactGraph = shuffledRDD.mapPartitions { iter =>
        // Same shape as every reducer job: TimedIO.pull is REDUCER_IN, the region total is REDUCER_CPU.
        val start = System.nanoTime()
        val iterTimed = TimedIO.pull(iter, metrics.reducerInAcc, null)
        // Start tracking Reducer Job CPU time
    
        // We use .next() for streaming read to avoid .toArray which will easily cause OOM
        val sList = scala.collection.mutable.ArrayBuilder.make[Int]()
        val tList = scala.collection.mutable.ArrayBuilder.make[String]()
        while(iterTimed.hasNext) {
            val tuple = iterTimed.next()
            sList += (tuple._1)
            tList += FixedLengthText.field(tuple._2, 1)
        }
        
        val sources = sList.result()
        val targetStrs = tList.result()
        sList.clear(); tList.clear()
        metrics.reducerJobTimeAcc.add(System.nanoTime() - start)
        
        // End tracking Reducer Job CPU time
        metrics.reducerJobTimeAcc.add(System.nanoTime() - start)
        Iterator((sources, targetStrs))
    }.collect()
    
    
    // === [PAGE RANK LOGIC 1] ===
    // We first gather all unique nodes existing in the entire graph and pre-compute their Out-Degrees.
    // The Driver does this centrally to create a global knowledge map that will be broadcasted to Reducers later.
    var startDriver = System.nanoTime()
    // Track all unique nodes (Sources AND Targets) and correctly parse Node ID
    val allNodes = scala.collection.mutable.HashSet[Int]()
    val outDegrees = scala.collection.mutable.HashMap[Int, Int]()
    
    // Trusted Driver performs the memory-intensive logic securely, preventing TEE memory leakage.
    for (rIdx <- 0 until numReducers) {
        val (sources, targetStrs) = compactGraph(rIdx)
        for (i <- 0 until sources.length) {
            if (sources(i) != Int.MaxValue) { // Real Check
                val key = sources(i)
                allNodes.add(key)
                val targets = targetStrs(i).split(",").map(_.trim).filter(_.nonEmpty)
                // Count ALL targets across multiple rows for the same source node!
                // This properly handles both Edge List and Adjacency List graph formats.
                outDegrees.update(key, outDegrees.getOrElse(key, 0) + targets.length)
                for (tStr <- targets) allNodes.add(tStr.toInt)
            }
        }
        compactGraph(rIdx) = null
    }
    compactGraph = null
    
    // === [PAGE RANK LOGIC 2] ===
    // Allocate globally reusable maps to prevent Driver thrashing
    // Every node starts with an initial baseline PageRank value of 1 (the typical damping factor baseline).
    val globalRanksMap = scala.collection.mutable.HashMap[Int, Double]()
    for (node <- allNodes) globalRanksMap(node) = 1.0
    val broadcastMap = scala.collection.mutable.HashMap[Int, Double]()
    // Cache the parsed String targets so we never call .split(",") again!
    // Instead of creating 30 Million tiny Array[Int] objects, we pack everything into 
    // a single giant flatArray and an offsetsArray per Reducer.
    val flatTargetsCache = new Array[Array[Int]](numReducers)
    val targetOffsetsCache = new Array[Array[Int]](numReducers)
    metrics.reducerJobTimeAcc.add((System.nanoTime() - startDriver) * numReducers)
    
    for (iter <- 1 to numIter) {
      
      // === [PAGE RANK LOGIC 3] ===
      // Broadcast the current iteration's Ranks map to all executors. 
      // The Reducers will use this Map to non-obliviously perform a local MapJoin and compute their target contributions.
      startDriver = System.nanoTime()
      // Pre-divide Rank by Global OutDegree AT THE DRIVER.
      // This totally prevents exponential rank explosion when a single node's edges are split across multiple RDD records.
      broadcastMap.clear()
      for ((nodeId, rank) <- globalRanksMap) {
          val deg = outDegrees.getOrElse(nodeId, 1)
          val safeDeg = if (deg == 0) 1 else deg
          broadcastMap(nodeId) = rank / safeDeg
      }
      val broadcastRanks = sc.broadcast(broadcastMap)
      metrics.reducerJobTimeAcc.add((System.nanoTime() - startDriver) * numReducers)
      
      // ==========================
      // Trigger iteration and receive highly compact SoA chunks
      val isFirstIter = (iter == 1)
      var collected = runPageRankIteration(shuffledRDD, broadcastRanks, metrics, isFirstIter)
      // ==========================
      
      // === [PAGE RANK LOGIC 4] ===
      // The Reducers have calculated exactly how much rank is being distributed out of each edge.
      // We gather these partial contributions centrally and sum them up for every target node.
      startDriver = System.nanoTime()
      
      // PageRank formula: PR(A) = (1 - d) + d * Sum(Incoming Contributions). Standard damping factor (d) is 0.85. 
      // Reset the state natively to (1-d) baseline
      for (nodeId <- allNodes) {
          globalRanksMap(nodeId) = 0.15
      }
      
      // Process extracted dense arrays efficiently on Driver
      for (rIdx <- 0 until numReducers) {
          val (contribs, targetStrs) = collected(rIdx)
          
          // Iteration 1: Parse the incoming strings, cache them as pure Int Arrays, and calculate contribs.
          if (isFirstIter) {
              val len = contribs.length
              var totalTargets = 0
              // Temp array just for building the flat array
              val tempTargets = new Array[Array[Int]](len)
              for (i <- 0 until len) {
                  if (targetStrs(i) != "DUMMY") {
                      // Added `.filter(_.nonEmpty)` before `.map(_.toInt)` to safely ignore
                      // empty strings originating from Sink Nodes (nodes with 0 out-degree).
                      val arr = targetStrs(i).split(",").map(_.trim).filter(_.nonEmpty).map(_.toInt)
                      tempTargets(i) = arr
                      totalTargets += arr.length
                  }
              }
              
              // Build the flat array and offsets
              val flatArr = new Array[Int](totalTargets)
              val offsetsArr = new Array[Int](len + 1)
              var currOffset = 0
              for (i <- 0 until len) {
                  offsetsArr(i) = currOffset
                  if (tempTargets(i) != null) {
                      val arr = tempTargets(i)
                      System.arraycopy(arr, 0, flatArr, currOffset, arr.length)
                      currOffset += arr.length
                      
                      val c = contribs(i)
                      // PageRank formula: PR(A) = (1 - d) + d * Sum(Incoming Contributions). Standard damping factor (d) is 0.85. 
                      // Inject the 0.85 accumulation into the final map
                      for (t <- arr) {
                          globalRanksMap(t) += 0.85 * c
                      }
                      // Free Memory
                      tempTargets(i) = null
                  }
              }
              offsetsArr(len) = currOffset // Cap the end
              flatTargetsCache(rIdx) = flatArr
              targetOffsetsCache(rIdx) = offsetsArr
          }
          
          // Iterations 2-10: NO STRINGS! Instant array traversal!
          else {
              val flatArr = flatTargetsCache(rIdx)
              val offsetsArr = targetOffsetsCache(rIdx)
              for (i <- 0 until contribs.length) {
                  val start = offsetsArr(i)
                  val end = offsetsArr(i+1)
                  if (start < end) {
                      val c = contribs(i)
                      var j = start
                      while (j < end) {
                          val t = flatArr(j)
                          // PageRank formula: PR(A) = (1 - d) + d * Sum(Incoming Contributions). Standard damping factor (d) is 0.85. 
                          // Inject the 0.85 accumulation into the final map
                          globalRanksMap(t) += 0.85 * c
                          j += 1
                      }
                  }
              }
          }
          collected(rIdx) = null
      }
      collected = null
      
      metrics.reducerJobTimeAcc.add((System.nanoTime() - startDriver) * numReducers)
      println(s"   -- Finished PR Iteration $iter")
    }
    
    
    // === [PAGE RANK LOGIC 5] ===
    startDriver = System.nanoTime()
    
    val dummyTemplate = new Array[String](numFields)
    for (f <- 0 until numFields) dummyTemplate(f) = "DUMMY"
    // Package the final PageRanks back into the string array format required by WeaveSaveResult.
    val collectedArr = new Array[(Int, Array[String])](globalRanksMap.size)
    var idx = 0
    for ((nodeId, rank) <- globalRanksMap) {
        val outArr = dummyTemplate.clone()
        outArr(0) = nodeId.toString
        outArr(1) = rank.toString
        collectedArr(idx) = (nodeId, outArr)
        idx += 1
    }
    
    // Convert back to RDD.
    val finalResultRDD = sc.parallelize(collectedArr, shuffledRDD.getNumPartitions)
    metrics.reducerJobTimeAcc.add((System.nanoTime() - startDriver) * numReducers)
    
    // Annihilate massive Scala Collections explicitly before returning!
    // These HashSets and HashMaps use tremendous amounts of object overhead.
    allNodes.clear()
    outDegrees.clear()
    globalRanksMap.clear()
    broadcastMap.clear()
    for (i <- 0 until numReducers) {
        flatTargetsCache(i) = null
        targetOffsetsCache(i) = null
    }
    
    (finalResultRDD, collectedArr)
  }
}

