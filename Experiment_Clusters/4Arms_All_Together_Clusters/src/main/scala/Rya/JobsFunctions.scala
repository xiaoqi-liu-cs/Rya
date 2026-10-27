package Rya

// Spark dependencies
import org.apache.spark.rdd.RDD
import org.apache.spark.SparkContext
import org.apache.spark.broadcast.Broadcast
// StorageLevel for memory optimization
import org.apache.spark.storage.StorageLevel

// Contains all Oblivious-Version Reducer-Side specific MapReduce jobs adapted for Rya.
object JobsFunctions {

  // ===============================================================================================
  // Dispatcher to execute Reducer Job and return (RDD[Tuple], Array[Tuple])
  // ===============================================================================================
  def runReducerJob(
      jobType: String,
      finalReducerRDD: RDD[(Int, Array[Byte])],
      metrics: RyaMetrics,
      numReducers: Int,
      nGlobalTotal: Int,
      globalHistogram: Array[Int],
      // real_counts(j): the REAL pairs reducer j owns, computed by RyaProtocol. Global Median only.
      realCounts: Array[Int],
      alpha: Double,
      docIDColumnIndex: Int,
      numFields: Int,
      // PUBLIC FixedLengthText width; Global Median pads its per-reducer slot to it.
      recordBytes: Int
  )(implicit sc: SparkContext): (RDD[_], RDD[(Int, Array[String])], Array[(Int, Array[String])]) = {
    // Every job returns
    //   _1  the RDD the run triggers and times,
    //   _2  the same result as (key, record), for printing, checking and saving. Where _1 still holds
    //       FixedLengthText bytes, _2 decodes them lazily: only the untimed steps after the run
    //       ever build the Array[String] records.
    //   _3  results the trusted driver computed itself (histogram, pagerank).
    def decoded(rdd: RDD[(Int, Array[Byte])]): RDD[(Int, Array[String])] = rdd.mapValues(FixedLengthText.decode)
    val noRecords = Array.empty[(Int, Array[String])]

    jobType.toLowerCase match {

      case "histogram" =>
        // Instant execution on Trusted Driver.
        val collectedArr = runHistogram(globalHistogram, metrics, numReducers)
        val empty = sc.emptyRDD[(Int, Array[String])]
        (empty, empty, collectedArr)

      // _1 the timed (key, count) pairs, one per slot; _2 their rows, built only by the untimed steps.
      case RyaConfig.HISTOGRAM_K_N =>
        val pairs = runHistogramKn(finalReducerRDD, metrics)
        (pairs, histogramKnRows(pairs), noRecords)

      case "globalsort" =>
        val sorted = runGlobalSort(finalReducerRDD, metrics)
        // Since Rya Next-Fit assigns smaller keys to smaller Reducer IDs, the collected array
        // is NATURALLY globally sorted (If beta = 1!!). No driver-side merge is mathematically needed.
        (sorted, decoded(sorted), noRecords)

      // "median" is kept as the legacy spelling of the per-key job, which is what it has always run.
      case "median" | "perkeymedian" =>
        // Rya's OHIST is exact (there is no beta sampling), so the histogram length IS the public
        // key-universe size; -DNUM_UNIQUE_KEYS overrides it when the universe is declared.
        // SAMPLING: a sampled run has no k-slot histogram; its k is the resolved
        // NUM_UNIQUE_KEYS that RyaJobs publishes as CURRENT_NUM_UNIQUE_KEYS (the histogram length otherwise).
        val kBound = if (publicKeyBound > 0) publicKeyBound
                     else if (globalHistogram != null) globalHistogram.length
                     else sys.props("CURRENT_NUM_UNIQUE_KEYS").toInt
        val medians = runPerKeyMedian(finalReducerRDD, metrics, numFields, kBound)
        (medians, medians, noRecords)

      case "globalmedian" =>
        // One result for the whole dataset, assembled on the trusted driver, so it is reported the
        // same way the histogram job is: no distributed result RDD, only the collected array.
        val collectedArr = runGlobalMedian(finalReducerRDD, metrics, numReducers, realCounts, numFields, recordBytes)
        val empty = sc.emptyRDD[(Int, Array[String])]
        (empty, empty, collectedArr)

      case "invertedindex" =>
        val postings = runInvertedIndex(finalReducerRDD, metrics, docIDColumnIndex)
        (postings, postings, noRecords)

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
        (drainedRDD, decoded(drainedRDD), noRecords)

      case _ =>
        println(Console.RED + s"Unknown Job Type: $jobType. Skip Reducer-Side Job!" + Console.RESET)
        (finalReducerRDD, decoded(finalReducerRDD), noRecords)
    }
  }

  // Emits the n slots of a reducer job in fixed chunks, as Spark pulls them, instead of first
  // building a second n-element array of tuples next to the job's own arrays. The slots, their
  // order and the work per slot are the same; building a chunk is charged to the job's output time
  // and to its total, exactly what the full array used to be charged.
  private final val EMIT_CHUNK = 65536
  private def emitInChunks[V](n: Int, metrics: RyaMetrics)(slot: Int => (Int, V)): Iterator[(Int, V)] =
    (0 until n by EMIT_CHUNK).iterator.flatMap { off =>
      val t = System.nanoTime()
      val len = math.min(EMIT_CHUNK, n - off)
      val buf = new Array[(Int, V)](len)
      var i = 0
      while (i < len) { buf(i) = slot(off + i); i += 1 }
      val d = System.nanoTime() - t
      metrics.reducerOutAcc.add(d)
      metrics.reducerJobTimeAcc.add(d)
      buf.iterator
    }

  // ===============================================================================================
  // Job: Histogram-k=n ("histogram-k=n", first named "samplinghistogram"): the exact histogram when the number
  // of keys k is NOT public, so no k-slot (k = n) histogram is built anywhere.
  //   map      every record becomes (key, 1): the payload shipped is the 1-field record "1" (RyaJobs).
  //   protocol SAMPLING=true (forced for this job): the sampled histogram only places the reducer boundaries;
  //            every reducer receives exactly n_r pairs, its real (key, 1) pairs and dummies.
  //   reducer  the exact counts of the keys it owns, doubly oblivious:
  //            1. pack (key, isDummy) of every slot and OSORT    -> equal keys contiguous, dummies last
  //            2. scan, in place: the last slot of every run of a real key becomes (key, run length), every
  //               other slot the dummy (Int.MaxValue, 0); selected with masks
  //            3. emit exactly n_r (key, count) Int pairs in slot order, one specialised Tuple2 per slot, so
  //               the work per slot is the same for a real and a dummy slot. No OCompact (k is not known, n_r
  //               pairs leave either way) and no Strings: the rows that the untimed check / save / print steps
  //               read are built from these pairs afterwards (histogramKnRows), as decoded() does for the
  //               record jobs.
  // The reducers own disjoint key ranges (globalsort's order), so every key is counted on one reducer and the
  // union of the reducers' real pairs is the exact histogram. Nothing here depends on k.
  // ===============================================================================================
  private final val HKN_DUMMY: Long = Int.MaxValue.toLong << 32   // (Int.MaxValue, 0)

  def runHistogramKn(shuffledRDD: RDD[(Int, Array[Byte])], metrics: RyaMetrics)(implicit sc: SparkContext): RDD[(Int, Int)] = {
    shuffledRDD.mapPartitions { iter =>
      val start = System.nanoTime()

      // --- 1. pack (key, isDummy) for every slot, real or dummy, and OSORT ---------------------------
      val metaB = scala.collection.mutable.ArrayBuilder.make[Long]()
      // Timing boundary: TimedIO.pull charges the pull only; the loop below counts as phase CPU.
      val iterTimed = TimedIO.pull(iter, metrics.reducerInAcc, null)
      while (iterTimed.hasNext) {
        val key = iterTimed.next()._1
        val diff = key ^ Int.MaxValue
        val isDummy = 1L - (((diff | -diff) >>> 31) & 1L)
        metaB += ((key.toLong << 32) | (isDummy << 31))
      }
      val meta = metaB.result()
      metaB.clear()
      val n = meta.length

      if (n == 0) {
        metrics.reducerJobTimeAcc.add(System.nanoTime() - start)
        Iterator.empty
      } else {
        OSORT_KeyCounterPair.runOSORT(meta)

        // --- 2. scan, in place: (key, isDummy) = meta >>> 31; slot i is read before it is written, and
        //        slot i + 1 is still the sorted input when slot i reads it.
        var run = 0L
        var i = 0
        while (i < n) {
          val cur = meta(i)
          val group = cur >>> 31
          run += 1L
          // lastMask = -1 iff slot i ends its run; i == n - 1 is a PUBLIC index, so it is peeled.
          val lastMask: Long = if (i == n - 1) -1L else { val d = group ^ (meta(i + 1) >>> 31); (d | -d) >> 63 }
          val realMask: Long = (group & 1L) - 1L                    // -1 iff isDummy == 0
          val mark = lastMask & realMask
          meta(i) = (((cur & 0xFFFFFFFF00000000L) | (run & 0xFFFFFFFFL)) & mark) | (HKN_DUMMY & ~mark)
          run = run & ~lastMask                                     // a new run starts after a run end
          i += 1
        }
        metrics.reducerJobTimeAcc.add(System.nanoTime() - start)

        // --- 3. emit exactly n (key, count) pairs, in fixed chunks as Spark pulls them -----------------
        (0 until n by EMIT_CHUNK).iterator.flatMap { off =>
          val t = System.nanoTime()
          val len = math.min(EMIT_CHUNK, n - off)
          val buf = new Array[(Int, Int)](len)
          var j = 0
          while (j < len) {
            val p = meta(off + j)
            buf(j) = ((p >>> 32).toInt, p.toInt)   // Tuple2$mcII$sp: no boxing, the same object for every slot
            j += 1
          }
          val d = System.nanoTime() - t
          metrics.reducerOutAcc.add(d)
          metrics.reducerJobTimeAcc.add(d)
          buf.iterator
        }
      }
    }
  }

  /** The (key, Array(key, count)) rows of runHistogramKn's pairs, dummy pairs as dummy rows. Built lazily and
    * only by the untimed steps after the run (check, save, print), like decoded() for the record jobs. */
  def histogramKnRows(pairs: RDD[(Int, Int)]): RDD[(Int, Array[String])] =
    pairs.mapPartitions(_.map { case (k, c) =>
      if (k == Int.MaxValue) (k, Array("DUMMY", "DUMMY")) else (k, Array(k.toString, c.toString))
    }, preservesPartitioning = true)

  // ===============================================================================================
  // Job: Histogram (100% Oblivious using OHIST Output)
  // Reducer computes NOTHING. Directly translates pre-calculated OHIST arrays.
  // ===============================================================================================
  def runHistogram(globalHistogram: Array[Int], metrics: RyaMetrics, numReducers: Int): Array[(Int, Array[String])] = {
    // Capture Driver execution time
    val startDriver = System.nanoTime()
    
    val n = globalHistogram.length
    val histData = new Array[(Int, Array[String])](n)
    
    for (i <- 0 until n) {
      val count = globalHistogram(i)
      val kStr = s"Index_$i"
      val kHash = kStr.hashCode
      histData(i) = (kHash, Array(kStr, count.toString))
    }
    
    // Record Driver execution time
    metrics.reducerJobTimeAcc.add((System.nanoTime() - startDriver) * numReducers)
    histData
  }
  
  // ===============================================================================================
  // Job: Global Sort (100% Oblivious using local OSORT + Slice)
  // Since the Dummies will always be at the end of Reducer (lastKey),
  // and we know the real_counts, we can directly pick the first real_counts real elements.
  // ===============================================================================================
  def runGlobalSort(shuffledRDD: RDD[(Int, Array[Byte])], metrics: RyaMetrics)(implicit sc: SparkContext): RDD[(Int, Array[Byte])] = {   
    shuffledRDD.mapPartitionsWithIndex { (partIdx, iter) =>
      // Start Record ReducerJob Time
      val start = System.nanoTime()
      
      // Oblivious Streaming! Use buffer only for Netty transfer
      val metaList = scala.collection.mutable.ArrayBuilder.make[Long]()
      // The records stay FixedLengthText bytes: OSORT moves references and never reads a record.
      val recordsList = scala.collection.mutable.ArrayBuilder.make[Array[Byte]]()
      
      // ===============================================================================================
      // In Rya (Memory Oblivious), we MUST NEVER use `if (isReal)` to skip Dummies.
      // If we did, the `ArrayBuilder` would only expand based on the number of Real records,
      // allowing the SGX Hypervisor to instantly deduce the exact real data count via memory allocation traces!
      // Therefore, we MUST blindly pack ALL records (Reals + Dummies) into the exact same arrays.
      // ===============================================================================================
      // Timing boundary: TimedIO.pull charges the pull only; the loop below counts as phase CPU.
      val iterTimed = TimedIO.pull(iter, metrics.reducerInAcc, null)
      while (iterTimed.hasNext) {
        val tuple = iterTimed.next()
        val key = tuple._1
        
        // Branchless detection of Int.MaxValue (Dummy)
        val diff = key ^ Int.MaxValue
        // If key == Int.MaxValue, diff = 0. (diff | -diff) sign bit is 0.
        // If key != Int.MaxValue, (diff | -diff) sign bit is strictly 1.
        val isReal = ((diff | -diff) >>> 31) & 1L
        val isDummy = 1L - isReal
        
        // Unconditionally append BOTH reals and dummies. Zero branch divergence.
        metaList += ((key.toLong << 32) | (isDummy << 31))
        recordsList += tuple._2
      }
      
      // Directly retrieve the underlying Array
      var meta = metaList.result()
      var records = recordsList.result()
      val n = meta.length
      
      // Free the initial massive array before the memory-intensive sort
      metaList.clear(); recordsList.clear()
      
      // 1. Perform Local Oblivious Sort within the Reducer
      OSORT_Record.runOSORT(meta, records)
      
      // 2. OBLIVIOUS RETURN:
      // We MUST NOT filter out Dummies here! It will leak Volume Pattern over the network.
      // We return exactly `n` records. The Dummy records securely sit at the tail.
      metrics.reducerJobTimeAcc.add(System.nanoTime() - start)
      emitInChunks(n, metrics) { i =>
        val k = (meta(i) >>> 32).toInt
        // Create bitmask: 0xFFFFFFFF if Dummy, 0x00000000 if Real
        val dummyMask = -(((meta(i) >>> 31) & 1L).toInt)
        // Branchless CMOV to recover Int.MaxValue identity
        val finalKey = (Int.MaxValue & dummyMask) | (k & ~dummyMask)
        val r = records(i)
        records(i) = null   // handed to Spark: free it as soon as Spark has consumed it
        (finalKey, r)
      }
    }
  }

  /** Column holding the value that the per-key median is taken over. */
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
   * VALUE_STRING:
   *   false - the value column is a number. ord() packs it into bits 30..0 of the sort key.
   *   true  - the value column is text. It has no order-preserving encoding into 31 bits, so it is
   *           carried beside the record and compared as text.
   */
  def valueString: Boolean = sys.props.getOrElse("VALUE_STRING", "false").trim.toLowerCase == "true"

  /**
   * VALUE_STRING_WIDTH: how many leading bytes of a text value the median compares.
   *   0  - the whole record width. Always exact, and the default, so leaving it alone changes nothing.
   *   W  - compare the first W bytes. Exact whenever no two distinct values of the column share their
   *        first W bytes. Enron Message-ID: the informative part is at most 22 bytes, so 24 is exact
   *        by the shape of the column; 18 already separates every value in the 2^24-row file.
   * PUBLIC, like VALUE_COLUMN_INDEX: it is declared, never derived from the data of a run.
   */
  def valueStringWidth: Int =
    try math.max(0, sys.props.getOrElse("VALUE_STRING_WIDTH", "0").toInt) catch { case _: NumberFormatException => 0 }

  /** Bias that puts negative values below positive ones inside the unsigned 31-bit ord field. */
  final val ORD_BIAS = 1L << 30
  private final val ORD_MAX = (1L << 31) - 1L

  /**
   * ORD_SCALE fixes the numeric resolution at two decimal places, so there is no scale to configure.
   * It is exact for every value column these experiments read: NY Taxi total_amount carries at most
   * two decimals (measured range -250.30 to 3006.35) and the synthetic columns are integers. The
   * 31-bit field then holds |v| < 2^30 / 100, i.e. about 1.07e7; JobsCheckCorrectness reports a value
   * that leaves that range rather than letting it wrap silently.
   */
  private final val ORD_SCALE = 2

  /**
   * ord(v) = v * 10^2 + 2^30, order preserving: v < v' if and only if ord(v) < ord(v').
   *
   * Parsed digit by digit: toInt cannot read "8.4" at all, and toDouble would put binary rounding
   * inside an order that has to be exact. A field that is not a number encodes as ord(0), and
   * JobsCheckCorrectness reports it instead of the job quietly agreeing with its own checker on data
   * neither of them could read.
   */
  def ordValue(s: String): Long = {
    val len = s.length
    var i = 0
    while (i < len && s.charAt(i) == ' ') i += 1          // FixedLengthText pads with spaces
    var neg = false
    if (i < len && (s.charAt(i) == '-' || s.charAt(i) == '+')) { neg = s.charAt(i) == '-'; i += 1 }
    var mant = 0L
    var frac = -1                                          // -1 until the '.' is seen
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
        stop = true                                        // trailing pad
      } else {
        ok = false; stop = true                            // not a number
      }
      i += 1
    }
    if (!ok) return ORD_BIAS
    var f = if (frac < 0) 0 else frac
    while (f < ORD_SCALE) { mant *= 10L; f += 1 }          // 8.4 and 8.40 must encode identically
    val o = (if (neg) -mant else mant) + ORD_BIAS
    if (o < 0L) 0L else if (o > ORD_MAX) ORD_MAX else o
  }

  /** true when ord() would leave the 31-bit field; only the correctness check calls this. */
  def ordOutOfRange(s: String): Boolean = {
    val d = try java.lang.Double.parseDouble(s.trim) catch { case _: Throwable => return false }
    val scaled = d * 100.0
    scaled + ORD_BIAS.toDouble < 0.0 || scaled + ORD_BIAS.toDouble > ORD_MAX.toDouble
  }

  /**
   * Blank-pads (or truncates) a value to exactly `w` characters. Space orders below every character
   * these value columns contain, so the padding does not change the lexicographic order - the same
   * convention FixedLengthText already uses for the tail of a record. `w` is the record's own
   * padded width, which is public and is always at least as long as any field inside it.
   *
   * The median's string path no longer calls this: BitonicSort_String.pack applies the same padding
   * while writing the value straight into its packed words, which saves one String per record.
   * Kept because it states the padding convention the packing relies on.
   */
  def padTo(s: String, w: Int): String = {
    val buf = new Array[Char](w)
    val m = if (s.length < w) s.length else w
    s.getChars(0, m, buf, 0)
    java.util.Arrays.fill(buf, m, w, ' ')
    new String(buf)
  }

  /** 1L when a == b, 0L otherwise. Branchless: (d|-d)>>63 is -1 for d != 0 and 0 for d == 0. */
  @inline private def eqFlag(a: Long, b: Long): Long = {
    val d = a ^ b
    ((d | -d) >> 63) + 1L
  }
  // ===============================================================================================
  // Job: Per-Key Median (doubly oblivious)
  //
  //   for every distinct key k:  output <k, the record whose value has rank floor((c_k - 1)/2)
  //                                        among the c_k values carried by k>
  //
  // 1. pack + OSORT by (key, isDummy, value)      -> every group is contiguous and value-sorted
  // 2. backward scan  tail(i) = # elements after i inside i's group
  // 3. forward  scan  rank(i) = # elements before i inside i's group
  //                   size(i) = rank(i) + tail(i) + 1
  //                   mark i iff real and rank(i) == (size(i) - 1) / 2
  // 4. OCOMPACT on the marks -> the selected medians move to the front, obliviously
  // 5. emit exactly K = min(numUniqueKeys, n) records
  // ===============================================================================================
  def runPerKeyMedian(
      shuffledRDD: RDD[(Int, Array[Byte])],
      metrics: RyaMetrics,
      numFields: Int,
      numUniqueKeys: Int
  )(implicit sc: SparkContext): RDD[(Int, Array[String])] = {
    val valueCol = valueColumnIndex
    // Two value domains, selected by PUBLIC configuration, never by the data.
    //     numeric  (VALUE_STRING=false): ord(v) packs into bits 30..0 of meta, one word per
    //              slot, and OSORT orders (key, isDummy, ord) in a single pass as before.
    //     string   (VALUE_STRING=true):  the ord field stays 0 and the blank-padded value is
    //              carried beside the record, compared by BitonicSort_String as the secondary
    //              key. 31 bits cannot hold an order-preserving encoding of a string column.
    val useString = valueString
    // Read on the driver and captured by the closure, like valueColumnIndex above, so the executors
    // never have to see the system property.
    val cfgWidth = valueStringWidth

    shuffledRDD.mapPartitionsWithIndex { (_, iter) =>
      val start = System.nanoTime()

      // --- pack: reals and dummies alike, no branch on isReal -------------------------------------
      val metaList = scala.collection.mutable.ArrayBuilder.make[Long]()
      val recordsList = scala.collection.mutable.ArrayBuilder.make[Array[Byte]]()
      // The string path needs the value beside the record; the numeric path never fills this builder.
      val valuesList = scala.collection.mutable.ArrayBuilder.make[Long]()
      var strWidth = -1                    // the record's public padded width, read from the first record
      var valueWords = 0                   // words per value; a public function of strWidth
      val packBuf = new Array[Long](16)    // one value's words, appended in one go
      // Timing boundary: TimedIO.pull charges the pull only; the loop below counts as phase CPU.
      val iterTimed = TimedIO.pull(iter, metrics.reducerInAcc, null)
      if (useString) {
        while (iterTimed.hasNext) {
          val tuple = iterTimed.next()
          val key = tuple._1
          val diff = key ^ Int.MaxValue
          val isReal = ((diff | -diff) >>> 31) & 1L
          val isDummy = 1L - isReal
          // Only the value column is read out of the FixedLengthText; the record itself stays bytes.
          // The ord field stays 0: the order inside a group comes from the packed value words.
          // Every record is padded to the same PUBLIC width, so the first one gives the width to
          // compare over. It is never shorter than a field inside it, so the order is the exact
          // lexicographic order of the values and no width has to be configured.
          if (strWidth < 0) {
            // VALUE_STRING_WIDTH = 0 keeps the old behaviour: compare the whole record width, which
            // is never shorter than a field inside it and therefore always exact. A declared width
            // compares only that many leading bytes; the correctness check still orders the FULL
            // values, so a width that is too small for the column fails the check.
            val recWidth = tuple._2.length
            strWidth = if (cfgWidth > 0 && cfgWidth < recWidth) cfgWidth else recWidth
            valueWords = BitonicSort_String.wordsFor(strWidth)
            require(valueWords <= packBuf.length, s"value width $strWidth needs $valueWords words")
          }
          metaList += ((key.toLong << 32) | (isDummy << 31))
          // Packed straight out of the record bytes: building the field's String first cost one
          // object and one extra pass over its characters for every one of the n slots.
          BitonicSort_String.packField(tuple._2, valueCol, strWidth, packBuf, 0, valueWords)
          var w = 0
          while (w < valueWords) { valuesList += packBuf(w); w += 1 }
          recordsList += tuple._2
        }
      } else {
        while (iterTimed.hasNext) {
          val tuple = iterTimed.next()
          val key = tuple._1
          val diff = key ^ Int.MaxValue
          val isReal = ((diff | -diff) >>> 31) & 1L
          val isDummy = 1L - isReal
          // Only the value column is read out of the FixedLengthText; the record itself stays bytes.
          val v = ordValue(FixedLengthText.field(tuple._2, valueCol)) * isReal
          metaList += ((key.toLong << 32) | (isDummy << 31) | v)
          recordsList += tuple._2
        }
      }
      var meta = metaList.result()
      var records = recordsList.result()
      var values = if (useString) valuesList.result() else null
      val n = meta.length
      metaList.clear(); recordsList.clear(); valuesList.clear()

      if (n == 0) {
        metrics.reducerJobTimeAcc.add(System.nanoTime() - start)
        Iterator.empty
      } else {
        // --- 1. group by key, order by value inside each group ------------------------------------
        // Same single sort, two comparators. The scans below are untouched: they read
        //     meta(i) >>> 31, which is (key, isDummy) on BOTH paths because the string path
        //     leaves the ord field zero.
        if (useString) BitonicSort_String.sort(meta, values, records, valueWords)
        else OSORT_Record.runOSORT(meta, records)
        values = null   // the value is not needed after the sort; free it before the scans

        // --- 2. backward scan: how many elements of my group come AFTER me ------------------------
        val tail = new Array[Int](n)
        var t = 0L
        var i = n - 1
        while (i >= 0) {
          // group identity is (key, isDummy) = the top 33 bits; the value must not take part
          val same = if (i == n - 1) 0L else eqFlag(meta(i) >>> 31, meta(i + 1) >>> 31)
          t = same * (t + 1L)
          tail(i) = t.toInt
          i -= 1
        }

        // --- 3. forward scan: rank inside the group, then mark the median -------------------------
        val sel = new Array[Int](n)
        var rank = 0L
        i = 0
        while (i < n) {
          val same = if (i == 0) 0L else eqFlag(meta(i) >>> 31, meta(i - 1) >>> 31)
          rank = same * (rank + 1L)
          val isReal = 1L - ((meta(i) >>> 31) & 1L)
          val size = rank + tail(i).toLong + 1L
          sel(i) = (eqFlag(rank, (size - 1L) / 2L) * isReal).toInt
          i += 1
        }

        // --- 4. oblivious compaction: the marked slots move to the front --------------------------
        OCompact_Record.run(meta, records, sel, n)

        // --- 5. emit a PUBLIC number of slots -----------------------------------------------------
        val outLen = math.min(numUniqueKeys, n)
        val dummyTemplate = Array.fill(numFields)("DUMMY")
      val tOut = System.nanoTime()
        val out = new Array[(Int, Array[String])](outLen)
        i = 0
        while (i < outLen) {
          val p = sel(i)                       // 1 for a real median, 0 for the tail padding
          val k = (meta(i) >>> 32).toInt
          val mask = -p
          // Every one of the outLen slots is decoded, real median or tail padding alike, so the
          // work per slot does not depend on how many keys this reducer actually holds.
          val cand = FixedLengthText.decode(records(i))
          out(i) = ((k & mask) | (Int.MaxValue & ~mask), if (p == 1) cand else dummyTemplate)
          i += 1
        }

      metrics.reducerOutAcc.add(System.nanoTime() - tOut)
        meta = null
        records = null
        metrics.reducerJobTimeAcc.add(System.nanoTime() - start)
        out.iterator
      }
    }
  }

  // ===============================================================================================
  // Job: Global Median (doubly oblivious)
  //
  //   ONE result for the whole dataset: the <key, record> pair sitting at the exact midpoint of the
  //   globally sorted data. The value column plays no part - the order is the key order the global
  //   sort already produces - so this job has no numeric / text value handling.
  //
  // 1. Global Sort:   the reducers run runGlobalSort above. OALLOC has already placed smaller keys
  //                   on smaller reducer IDs, so reducer j holds the j-th contiguous key range and
  //                   its real_counts(j) reals sit in front of its dummies after the local OSORT.
  // 2. Target Index:  from real_counts the driver computes the target reducer r_target and the local
  //                   index i_target of the median inside that reducer's real elements.
  // 3. Linear Scan:   EVERY reducer scans its ENTIRE local buffer and emits exactly one pair. The
  //                   target reducer emits the pair whose local rank is i_target, every other
  //                   reducer emits a dummy of the same fixed width.
  // 4. Collect:       the driver reads the median out of slot r_target.
  //
  // Data obliviousness      : the driver-side scan over real_counts is branchless and always runs r
  //                           iterations; the reducer scan touches every slot and selects with a
  //                           mask, so neither trace depends on where the median sits.
  // Communication obliviousness: every reducer sends exactly one pair of exactly recordBytes bytes.
  // ===============================================================================================
  def runGlobalMedian(
      shuffledRDD: RDD[(Int, Array[Byte])],
      metrics: RyaMetrics,
      numReducers: Int,
      realCounts: Array[Int],
      numFields: Int,
      recordBytes: Int
  )(implicit sc: SparkContext): Array[(Int, Array[String])] = {
    // --- 1. Global Sort ------------------------------------------------------------------------
    val sortedRDD = runGlobalSort(shuffledRDD, metrics)

    // --- 2. Target Index, on the trusted driver ------------------------------------------------
    val startDriver = System.nanoTime()
    var totalReals = 0L
    var j = 0
    while (j < numReducers) { totalReals += realCounts(j).toLong; j += 1 }
    if (totalReals == 0L) {
      metrics.reducerJobTimeAcc.add((System.nanoTime() - startDriver) * numReducers)
      println(Console.YELLOW + "      [Global Median] no real records; nothing to report." + Console.RESET)
      return Array.empty[(Int, Array[String])]
    }
    val midIndex = totalReals / 2L
    // Branchless prefix scan. `hit` is 1 for exactly one j - the first reducer whose prefix sum
    // exceeds midIndex - because `found` latches after the first hit. The loop always runs r times.
    var targetReducer = 0L
    var targetLocalIndex = 0L
    var acc = 0L
    var found = 0L
    j = 0
    while (j < numReducers) {
      val c = realCounts(j).toLong
      // 1 iff acc + c > midIndex: the sign bit of midIndex - (acc + c) is set exactly then.
      val exceeds = ((midIndex - (acc + c)) >>> 63) & 1L
      val hit = exceeds & (1L - found)
      targetReducer += hit * j.toLong
      targetLocalIndex += hit * (midIndex - acc)
      found |= hit
      acc += c
      j += 1
    }
    val rTarget = targetReducer.toInt
    val iTarget = targetLocalIndex.toInt
    val driverTime = System.nanoTime() - startDriver
    println(s"      [Global Median] N_real=$totalReals, midIndex=$midIndex -> reducer $rTarget, local index $iTarget")

    // --- 3. Linear Scan, identical on every reducer --------------------------------------------
    val medianSlots = sortedRDD.mapPartitionsWithIndex { (partIdx, iter) =>
      val start = System.nanoTime()
      // The sort upstream already charged its own arrival and CPU. Measure what pulling from it
      // costs here and subtract it, so this region reports the scan and nothing else.
      val upstream = TimedIO.pull(iter, null, null)
      // Branchless: 1 iff this partition is the target reducer.
      val dTarget = partIdx ^ rTarget
      val isTargetReducer = 1 - ((dTarget | -dTarget) >>> 31)
      // Every reducer emits a pair of the SAME public width, so the driver sees one uniform slot
      // per reducer and the network cannot tell the target apart from the others.
      var outKey = Int.MaxValue
      var outRec = FixedLengthText.filler(numFields, recordBytes)
      var idx = 0
      while (upstream.hasNext) {
        val tuple = upstream.next()
        val dIdx = idx ^ iTarget
        val isTargetIndex = 1 - ((dIdx | -dIdx) >>> 31)
        // The median ONLY IF this is the right reducer AND the right local index.
        val hit = isTargetReducer & isTargetIndex
        val mask = -hit
        outKey = (tuple._1 & mask) | (outKey & ~mask)
        // A reference cannot be masked. The inline conditional still evaluates both sides and
        // performs one reference write per slot, so the access pattern is the same on every slot.
        outRec = if (hit == 1) tuple._2 else outRec
        idx += 1
      }
      metrics.reducerJobTimeAcc.add(System.nanoTime() - start - upstream.nanos)
      emitInChunks(1, metrics) { _ => (outKey, outRec) }
    }.collect()

    // --- 4. Collect Result ---------------------------------------------------------------------
    val slot = medianSlots(rTarget)
    val medianRecord = (slot._1, FixedLengthText.decode(slot._2))
    println(Console.GREEN + s"     >>> GLOBAL MEDIAN RECORD: ${medianRecord._2.mkString(",")}" + Console.RESET)

    metrics.reducerJobTimeAcc.add(driverTime * numReducers)
    Array(medianRecord)
  }

  // ===============================================================================================
  // Job: Inverted Index (per key, doubly oblivious)
  //
  //   for every distinct word k:  its posting list, delivered as the contiguous run of
  //                               <Word, DocID> pairs that the sort has already grouped together.
  // ===============================================================================================
  def runInvertedIndex(shuffledRDD: RDD[(Int, Array[Byte])], metrics: RyaMetrics, docIDColumnIndex: Int)(implicit sc: SparkContext): RDD[(Int, Array[String])] = {
    shuffledRDD.mapPartitionsWithIndex { (_, iter) =>
      val start = System.nanoTime()

      // Pack reals and dummies alike: skipping dummies would make the allocation trace reveal the
      // real record count.
      val metaList = scala.collection.mutable.ArrayBuilder.make[Long]()
      val recordsList = scala.collection.mutable.ArrayBuilder.make[Array[String]]()
      // Timing boundary: TimedIO.pull charges the pull only; the loop below counts as phase CPU.
      val iterTimed = TimedIO.pull(iter, metrics.reducerInAcc, null)
      while (iterTimed.hasNext) {
        val tuple = iterTimed.next()
        val key = tuple._1
        val diff = key ^ Int.MaxValue
        val isReal = ((diff | -diff) >>> 31) & 1L
        val isDummy = 1L - isReal
        metaList += ((key.toLong << 32) | (isDummy << 31))
        // The doc-ID column is read out of every record, real or dummy, before choosing.
        val docId = FixedLengthText.field(tuple._2, docIDColumnIndex)
        val docIdStr = if (isReal == 1L) docId else "DUMMY"
        recordsList += Array(docIdStr)
      }
      var meta = metaList.result()
      var records = recordsList.result()
      val n = meta.length
      metaList.clear(); recordsList.clear()

      // Cluster identical words. Dummies carry key Int.MaxValue and sink to the tail.
      OSORT_Record.runOSORT(meta, records)

      // Emit exactly n pairs, dummies included: the output volume must not depend on how many
      // postings this reducer actually holds.
      metrics.reducerJobTimeAcc.add(System.nanoTime() - start)
      emitInChunks(n, metrics) { i =>
        val r = records(i)
        records(i) = null
        ((meta(i) >>> 32).toInt, r)
      }
    }
  }


  // ===============================================================================================
  // Job: PageRank (100% OBLIVIOUS version based on Opaque Sort-Merge Join)
  // Eliminates HashMap to prevent Memory Access Leakage.
  // Uses pre-calculated OutDegree (record(2)) to prevent .split(",") Timing Leakage.
  // ===============================================================================================
  def runPageRankIteration(
      localGraphRDD: RDD[(Int, Array[Byte])], 
      broadcastRanks: Broadcast[scala.collection.mutable.HashMap[Int, Double]],
      metrics: RyaMetrics,
      isFirstIter: Boolean
  )(implicit sc: SparkContext): Array[(Array[Double], Array[String])] = {
    
    localGraphRDD.mapPartitionsWithIndex { (partIdx, iter) =>
      // Start Recording ReducerJob Time
      val start = System.nanoTime()
      
      // Get broadcasted value from Driver
      val ranksIter = broadcastRanks.value.iterator
      
      // Streaming read to avoid .toArray which will easily cause OOM
      // ArrayBuilder.make[Double] prevents massive JVM primitive boxing (Double -> java.lang.Double Object),
      // dramatically reducing memory fragmentation and GC pauses in TEE.
      val metaList = scala.collection.mutable.ArrayBuilder.make[Long]()
      val recordsList = scala.collection.mutable.ArrayBuilder.make[Array[String]]()
      
      // 1. Pack Ranks (Tag bit 30 = 0, so Ranks appear BEFORE Edges for the same NodeID)
      // Stream directly from the Iterator instead of traversing an allocated Array
      while (ranksIter.hasNext) {
          val (rKey, rVal) = ranksIter.next()
          // Key in high 32 bits, Dummy bit 31 = 0, Tag bit 30 = 0
          metaList += ((rKey.toLong << 32) | 0L)
          
          // Pad to length 4. We reserve index 0 as "0.0" so we can update finalContrib in-place 
          // later WITHOUT allocating new arrays inside the massive n_total loop!
          recordsList += (Array("0.0", rVal.toString, "DUMMY", "1"))
      }
      
      // 2. Pack Edges (Tag bit 30 = 1, so Edges appear AFTER Ranks for the same NodeID)
      var n_edges = 0
      // Timing boundary: TimedIO.pull charges the pull only; the loop below counts as phase CPU.
      val iterTimed = TimedIO.pull(iter, metrics.reducerInAcc, null)
      while (iterTimed.hasNext) {
          val tuple = iterTimed.next()
          val eKey = tuple._1
          
          // Branchless Dummy check
          val isReal = (((eKey ^ Int.MaxValue) | -(eKey ^ Int.MaxValue)) >>> 31) & 1L
          val isDummy = 1L - isReal
          
          // Key in high 32 bits, Dummy bit 31, Tag bit 30 = 1
          metaList += ((eKey.toLong << 32) | (isDummy << 31) | (1L << 30))
          
          // PageRank rewrites record slots, so it works on the decoded record (pokec: 3 small fields).
          val r = FixedLengthText.decode(tuple._2)
          val rLen = r.length
          
          // Strict Fixed-Length Padding 
          val paddedR = Array("0.0", "0", "DUMMY", "1")
          
          // Defensive safe-read pointer. If `r` is completely empty (rLen == 0), accessing r(0) will throw 
          // an IndexOutOfBoundsException (which is a massive side-channel leak). 
          // By falling back to `paddedR`, we guarantee a safe memory read without breaking execution flow.
          val safeR = if (rLen > 0) r else paddedR
          
          // We MUST ALWAYS execute exactly 3 loop iterations, regardless of the actual `rLen`.
          for (i <- 0 until 3) {
              // Branchless math: 1 if i < rLen, 0 if i >= rLen
              val b_valid = ((i - rLen) >>> 31) & 1
              
              // Mask the index. If invalid (b_valid == 0), we safely read from index 0 to avoid OutOfBounds.
              val safeIdx = i * b_valid
              
              // Safe fetch. Execution cost is now absolutely uniform.
              val readVal = safeR(safeIdx)
              
              // Unconditionally evaluate the assignment. Scala's inline if-else compiles safely into 
              // uniform JVM opcodes without deep jump branching overhead.
              paddedR(i + 1) = if (b_valid == 1) readVal else paddedR(i + 1)
          }
          
          recordsList += paddedR
          n_edges += 1
      }
      
      // Extract unboxed primitive arrays directly.
      var meta = metaList.result()
      var records = recordsList.result()
      val n_total = meta.length
      metaList.clear(); recordsList.clear()
      
      // 3. OBLIVIOUS SORT: Joins Ranks and Edges together securely!
      OSORT_Record.runOSORT(meta, records)
      
      // 4. Branchless Linear Scan to propagate Ranks to Edges
      // Since Driver broadcasts (Rank / OutDegree), currentContrib holds the fully calculated 
      // fractional contribution. If a record stream begins with an edge missing its rank 
      // (defensive scenario), it should carry 0.0.
      var currentContrib = 0.0
      val safeParseArr = Array("", "0.0")
      // Public indicator vector to guide the Oblivious Compaction.
      // 1 signifies a valid Edge record that must be clustered at the front; 0 marks an obsolete Rank descriptor.]
      var selectedList = new Array[Int](n_total)
      for (i <- 0 until n_total) {
          val m = meta(i)
          val tag = ((m >>> 30) & 1L).toInt
          val bit_isDummy = ((m >>> 31) & 1L).toInt
          
          val b_isReal = 1 - bit_isDummy
          val record = records(i)
          
          // Eradicate Try-Catch Execution Trace Leak!
          // Throwing an exception (NumberFormatException) for Dummies creates a massive CPU execution 
          // trace spike. We use the "Single-Cache-Line Array" trick to branchlessly select a valid string.
          // A 2-element array (32 bytes total) perfectly fits inside a single 64-byte CPU cache line.
          // Therefore, accessing safeParseArr(bit_isDummy) causes ZERO memory access pattern leakage!
          safeParseArr(0) = record(1)
          val strToParse = safeParseArr(bit_isDummy)
          val parsedRank = strToParse.toDouble
          
          currentContrib = (parsedRank * (1 - tag)) + (currentContrib * tag)
          val finalContrib = currentContrib * b_isReal * tag
          
          // Update the string directly into the reserved Slot 0.
          record(0) = finalContrib.toString

          // Replaced `meta(i) = (key.toLong << 32) | (bit_isDummy.toLong << 31)`.
          // Directly mask out bit 30 (the tracking tag bit) using bitwise AND `~1L << 30`. 
          meta(i) = m & ~(1L << 30)

          // Isolate the target bitmask for compaction routing. Valid edges (tag=1) are preserved.
          selectedList(i) = tag
      }
      
      // 5. OCompact for OBLIVIOUS SINK
      // This routes all valid data indices seamlessly to the front of the meta array without any dynamic branches.]
      OCompact_Record.run(meta, records, selectedList, n_total)
      
      // 6. We extract EXACTLY n_edges items (Reals AND Dummies).
      // every reducer returns the EXACT same amount of data to the Driver!
      // This achieves 100% Communication Obliviousness!
      val contribs = new Array[Double](n_edges)
      // Only send the heavy String array over the network in the FIRST iteration.
      val targetStrs = if (isFirstIter) new Array[String](n_edges) else Array.empty[String]
      for (i <- 0 until n_edges) {
          // `records` has been securely clustered by OCompact.
          val targetRecord = records(i)

          contribs(i) = targetRecord(0).toDouble
          if (isFirstIter) {
              // Index 2 is the original targets string
              targetStrs(i) = targetRecord(2) 
          }
      }
      
      // Free Memory
      meta = null
      records = null
      selectedList = null
      
      // Record ReducerJob Time
      metrics.reducerJobTimeAcc.add(System.nanoTime() - start)
      Iterator((contribs, targetStrs))
    }.collect() // Instant collect of pure data
  }

  // ===============================================================================================
  // Job: PageRank Full
  // Trusted Driver gathers constant-volume array, strips Dummies safely,
  // updates Ranks, and broadcasts. Finally, rebuilds full `n` RDD for Oblivious Disk Save.
  // ===============================================================================================
  def runPageRankFull(
      shuffledRDD: RDD[(Int, Array[Byte])], 
      metrics: RyaMetrics, 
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
              var tempTargets = new Array[Array[Int]](len)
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
              tempTargets = null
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

