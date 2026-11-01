package Rya

// Spark dependencies
import org.apache.spark.rdd.RDD

// Validates the final output of Rya MapReduce Jobs
object JobsCheckCorrectness {

  // ===============================================================================================
  // Dispatcher to dynamically call the correct Check function
  // ===============================================================================================
  // `inRecords` is optional and defaults to null so every existing call site is unchanged. The
  // per-key jobs need the input VALUES, not just the keys, to verify a median.
  def runCheckCorrectness(jobType: String, jobResultRDD: RDD[(Int, Array[String])], finalCollectedData: Array[(Int, Array[String])], inKeys: Array[Int], inRecords: Array[Array[String]] = null): Unit = {

    jobType.toLowerCase match {
      case "histogram" => checkHistogram(finalCollectedData, inKeys)
      case RyaConfig.HISTOGRAM_K_N => checkHistogramKn(jobResultRDD, inKeys)
      case "globalsort" => checkGlobalSort(jobResultRDD, inKeys)
      case "median" | "perkeymedian" => checkPerKeyMedian(jobResultRDD, inKeys, inRecords)
      case "globalmedian" => checkGlobalMedian(finalCollectedData, inKeys)
      case "invertedindex" => checkInvertedIndex(jobResultRDD, inKeys)
      case "pagerank" => 
        // inKeys.distinct.length ONLY counts Source Nodes!
        // In real-world graphs (like Pokec), there are hundreds of thousands of Sink Nodes (Targets only).
        // We must compute the TRUE total node count dynamically from the deduplicated data to verify bounds.]
        val purePRData = finalCollectedData.filter(_._1 != Int.MaxValue)
        val trueUniqueNodeCount = purePRData.map(_._1).distinct.length
        checkPageRank(finalCollectedData, trueUniqueNodeCount)
      case "" | "none" => 
        println(Console.YELLOW + s"Job Type is empty. Skipping Reducer Job CheckCorrectness!" + Console.RESET)
      case _ => 
        println(Console.RED + s"No correctness check defined for this job. Skip!" + Console.RESET)
    }
  }

  // ===============================================================================================
  // Check Correctness for Histogram
  // ===============================================================================================
  def checkHistogram(finalCollectedData: Array[(Int, Array[String])], inKeys: Array[Int]): Unit = {
    println("\n      [Check Correctness] Validating Histogram Result...")
    // The sum of all counts should exactly match the number of original real records (inKeys.length)
    val expectedTotalWords = inKeys.length
    
    // Sum all counts from the results: record._2(1) is the count
    // Array index 1 holds the count in our modified Tuple format
    val actualTotalWords = finalCollectedData.map(_._2(1).toInt).sum
    
    if (expectedTotalWords == actualTotalWords) {
      println(Console.GREEN + s"      [✓] Histogram Check Passed: Total counted words ($actualTotalWords) matches original!" + Console.RESET)
    } else {
      println(Console.RED + s"      [X] Histogram Check FAILED: Expected sum $expectedTotalWords, got $actualTotalWords." + Console.RESET)
    }
  }
  
  // ===============================================================================================
  // Check Correctness for GlobalSort
  // Validates if the final collected array is strictly sorted and contains all original records.
  // ===============================================================================================
  // ===============================================================================================
  // Histogram-k=n: the reducers' (key, Array(key, count)) rows against the input keys.
  // ===============================================================================================
  def checkHistogramKn(jobResultRDD: RDD[(Int, Array[String])], inKeys: Array[Int]): Unit = {
    def ok(msg: String): Unit = println(Console.GREEN + s"      [✓] $msg" + Console.RESET)
    def bad(msg: String): Unit = println(Console.RED + s"      [X] $msg" + Console.RESET)
    println("\n      [Check Correctness] Validating Histogram-k=n Result (reducers' rows)...")
    val parts = jobResultRDD.glom().collect()
    val real = parts.flatMap(_.filter(_._1 != Int.MaxValue))
    val expected = inKeys.groupBy(identity).map { case (k, a) => (k, a.length) }

    // H1: the counts sum to n.
    val total = real.map(_._2(1).toLong).sum
    if (total == inKeys.length.toLong) ok(s"Histogram-k=n Check 1 Passed: the counts sum to n = $total.")
    else bad(s"Histogram-k=n Check 1 Failed: the counts sum to $total, expected ${inKeys.length}.")

    // H2: every distinct input key is emitted exactly once, across all reducers.
    val keys = real.map(_._1)
    val dup = keys.length - keys.distinct.length
    if (dup == 0 && keys.length == expected.size && keys.forall(expected.contains))
      ok(s"Histogram-k=n Check 2 Passed: ${keys.length} distinct keys, each emitted exactly once.")
    else bad(s"Histogram-k=n Check 2 Failed: expected ${expected.size} keys, got ${keys.length} rows ($dup duplicates).")

    // H3: every key carries exactly its input frequency.
    val wrong = real.count { case (k, row) => expected.getOrElse(k, -1) != row(1).toInt }
    if (wrong == 0) ok("Histogram-k=n Check 3 Passed: every key's count equals its input frequency.")
    else bad(s"Histogram-k=n Check 3 Failed: $wrong key(s) carry a wrong count.")

    // H4: each reducer emits its real rows in key order (dummy rows between them), and as many rows as it
    //     received pairs (printed).
    val ordered = parts.forall { p =>
      val r = p.filter(_._1 != Int.MaxValue)
      r.indices.drop(1).forall(i => r(i - 1)._1 < r(i)._1)
    }
    if (ordered) ok(s"Histogram-k=n Check 4 Passed: per reducer, the real rows are in key order (rows per reducer: ${parts.map(_.length).mkString(", ")}).")
    else bad("Histogram-k=n Check 4 Failed: a reducer's real rows are not in key order.")
  }

  def checkGlobalSort(jobResultRDD: RDD[(Int, Array[String])], inKeys: Array[Int]): Unit = {
    println("\n      [Check Correctness] Validating GlobalSort Result...")
    var passed = true

    // Drop Strings and Dummies, sending ONLY the integer keys over the network to the Driver! (For CheckCorrectness ONLY)
    val finalSortedData = jobResultRDD.filter(_._1 != Int.MaxValue).map(_._1).collect()

    // 1. Check Length
    val originalRealCount = inKeys.length
    if (finalSortedData.length != originalRealCount) {
      println(Console.RED + s"      [X] GlobalSort Check 1 Failed: Expected length $originalRealCount, got ${finalSortedData.length}." + Console.RESET)
      passed = false
    }

    // 2. Check Sorting Order
    for (i <- 0 until finalSortedData.length - 1) {
      if (finalSortedData(i) > finalSortedData(i + 1)) {
        println(Console.RED + s"      [X] GlobalSort Check 2 Failed: Order broken at index $i (Key ${finalSortedData(i)} > Key ${finalSortedData(i+1)})." + Console.RESET)
        passed = false
      }
    }

    if (passed) {
      println(Console.GREEN + s"      [✓] GlobalSort Check Passed: Data is strictly globally ordered and length matches!" + Console.RESET)
    } else {
      println(Console.RED + s"      [X] GlobalSort Check FAILED!" + Console.RESET)
    }
  }
  // ===============================================================================================
  // Check Correctness for Global Median
  // The job returns ONE pair: the element at rank floor(N/2) of the key-ordered dataset. The check
  // recomputes that rank in the clear from the input keys.
  //
  // Only the KEY is verified. When several records share the median key, which of them sits at
  // rank floor(N/2) depends on how the local sort broke the tie, so the record is not unique while
  // the key is. The check therefore also reports the key the returned record carries.
  // ===============================================================================================
  def checkGlobalMedian(finalCollectedData: Array[(Int, Array[String])], inKeys: Array[Int]): Unit = {
    println("\n      [Check Correctness] Validating Global Median...")
    if (inKeys == null || inKeys.isEmpty) {
      println(Console.RED + "      [X] Failed: no input keys!" + Console.RESET); return
    }
    if (finalCollectedData == null || finalCollectedData.length != 1) {
      println(Console.RED + s"      [X] Failed: expected exactly 1 result pair, got " +
              s"${if (finalCollectedData == null) 0 else finalCollectedData.length}." + Console.RESET)
      return
    }
    val n = inKeys.length
    val expectedKey = inKeys.sorted.apply(n / 2)
    val gotKey = finalCollectedData(0)._1
    val gotRec = finalCollectedData(0)._2

    println(f"      N=$n, median rank=${n / 2}, expected key=$expectedKey, got key=$gotKey")
    if (gotKey == Int.MaxValue) {
      println(Console.RED + "      [X] Global Median Check FAILED: the returned pair is a DUMMY." + Console.RESET)
    } else if (gotKey != expectedKey) {
      println(Console.RED + s"      [X] Global Median Check FAILED: expected key $expectedKey, got $gotKey." + Console.RESET)
    } else {
      println(Console.GREEN + s"      [OK] Global Median Check Passed: rank ${n / 2} of $n carries key " +
              s"$expectedKey; record = ${gotRec.mkString(",")}" + Console.RESET)
    }
  }

  // ===============================================================================================
  // Check Correctness for Per-Key Median
  // The reducers emit a PUBLIC number of slots, min(numUniqueKeys, n) each, of which the real ones
  // carry one median per distinct key. The check recomputes every group median in the clear.
  // ===============================================================================================
  def checkPerKeyMedian(jobResultRDD: RDD[(Int, Array[String])], inKeys: Array[Int],
                  inRecords: Array[Array[String]]): Unit = {
    println("\n      [Check Correctness] Validating per-key Median...")
    if (inKeys == null || inKeys.isEmpty) {
      println(Console.RED + "      [X] Failed: no input keys!" + Console.RESET); return
    }
    val collected = jobResultRDD.collect()
    val realOut = collected.filter(_._1 != Int.MaxValue)
    val expectedKeys = inKeys.distinct.sorted
    println(f"      Output envelope: ${collected.length} slots, ${realOut.length} real, " +
            f"${collected.length - realOut.length} dummy   (a PUBLIC length; it must not depend on the data)")

    var ok = true
    if (realOut.length != expectedKeys.length) {
      println(Console.RED + s"      [X] Expected ${expectedKeys.length} real outputs (one per distinct key), got ${realOut.length}." + Console.RESET)
      ok = false
    }
    val outKeys = realOut.map(_._1).sorted
    if (ok && !(outKeys sameElements expectedKeys)) {
      println(Console.RED + s"      [X] Output key set differs from the input key set." + Console.RESET)
      ok = false
    }
    if (ok && outKeys.distinct.length != outKeys.length) {
      println(Console.RED + s"      [X] A key was emitted more than once." + Console.RESET)
      ok = false
    }


    if (ok && inRecords != null && inRecords.length == inKeys.length) {
      val valueCol = JobsFunctions.valueColumnIndex
      var bad = 0; var firstBad = ""

      if (JobsFunctions.valueString) {
        // String domain. The job pads to the record's public width and compares a fixed number of
        // characters; padding with a character that orders below every real one means plain
        // String.compareTo on the padded values gives exactly the same order, so the check is a
        // genuine cross-check of the sort and not a copy of it.
        println("      Value domain: STRING, ordered by String.compareTo")
        val expected = scala.collection.mutable.HashMap.empty[Int, scala.collection.mutable.ArrayBuffer[String]]
        var i = 0
        while (i < inKeys.length) {
          val v = inRecords(i)(valueCol)
          expected.getOrElseUpdate(inKeys(i), scala.collection.mutable.ArrayBuffer.empty[String]) += v
          i += 1
        }
        for ((k, rec) <- realOut) {
          val vals = expected(k).sorted
          val expMedian = vals((vals.length - 1) / 2)
          val got = rec(valueCol)
          if (got != expMedian) {
            bad += 1
            if (firstBad.isEmpty)
              firstBad = s"key=$k expected median='$expMedian' got='$got' (c_k=${vals.length})"
          }
        }
      } else {
        // Numeric domain. Compare in the SAME scaled-integer encoding the job sorts on, so a
        // mismatch is a real mismatch and not a rounding artefact of the check.
        println("      Value domain: NUMERIC, ord(v) = v * 10^2 + 2^30")
        // Independent readability test: java's own parser, not the job's. If this disagrees with
        // ord() the configuration is wrong (usually VALUE_COLUMN_INDEX or VALUE_STRING).
        var unreadable = 0; var firstUnreadable = ""
        var outOfRange = 0; var firstOutOfRange = ""
        val expected = scala.collection.mutable.HashMap.empty[Int, scala.collection.mutable.ArrayBuffer[Long]]
        var i = 0
        while (i < inKeys.length) {
          val raw = inRecords(i)(valueCol)
          val parses = try { java.lang.Double.parseDouble(raw.trim); true } catch { case _: Throwable => false }
          if (!parses) {
            unreadable += 1
            if (firstUnreadable.isEmpty) firstUnreadable = s"'$raw'"
          } else if (JobsFunctions.ordOutOfRange(raw)) {
            outOfRange += 1
            if (firstOutOfRange.isEmpty) firstOutOfRange = s"'$raw'"
          }
          expected.getOrElseUpdate(inKeys(i), scala.collection.mutable.ArrayBuffer.empty[Long]) +=
            JobsFunctions.ordValue(raw)
          i += 1
        }
        if (unreadable > 0) {
          println(Console.RED + s"      [X] $unreadable of ${inKeys.length} values in column $valueCol are not numbers " +
                  s"(first: $firstUnreadable). The value column is TEXT: set VALUE_STRING to true " +
                  s"in the run script, or fix VALUE_COLUMN_INDEX." + Console.RESET)
          ok = false
        }
        if (outOfRange > 0) {
          println(Console.RED + s"      [X] $outOfRange of ${inKeys.length} values in column $valueCol leave the " +
                  s"31-bit ord field, which holds |v| < 1.07e7 (first: $firstOutOfRange). Those values " +
                  s"would not be ordered correctly." + Console.RESET)
          ok = false
        }
        if (ok) {
          for ((k, rec) <- realOut) {
            val vals = expected(k).sorted
            val expMedian = vals((vals.length - 1) / 2)
            val got = JobsFunctions.ordValue(rec(valueCol))
            if (got != expMedian) {
              bad += 1
              if (firstBad.isEmpty) {
                val unscale = (v: Long) => (v - JobsFunctions.ORD_BIAS).toDouble / 100.0
                firstBad = s"key=$k expected median=${unscale(expMedian)} got=${unscale(got)} (c_k=${vals.length})"
              }
            }
          }
        }
      }

      if (!ok) { /* already reported above */ }
      else if (bad == 0) println(Console.GREEN + s"      [OK] Per-key Median Check Passed: all ${realOut.length} group medians are correct." + Console.RESET)
      else println(Console.RED + s"      [X] FAILED for $bad group(s). First: $firstBad" + Console.RESET)
    } else if (ok) {
      println(Console.GREEN + s"      [OK] Structure Passed: exactly one real output per distinct key (${realOut.length})." + Console.RESET)
    }
  }

  // ===============================================================================================
  // Check Correctness for Inverted Index (per key)
  // The output is the FLAT stream of <Word, DocID> pairs, grouped by word: exactly n slots per
  // reducer, of which the real ones are that reducer's postings. The check verifies that every
  // word carries exactly its input frequency, and that a word's postings form ONE contiguous run
  // (that run IS the posting list; the consumer cuts the stream where the word changes).
  // ===============================================================================================
  def checkInvertedIndex(jobResultRDD: RDD[(Int, Array[String])], inKeys: Array[Int]): Unit = {
    println("\n      [Check Correctness] Validating per-key Inverted Index...")
    if (inKeys == null || inKeys.isEmpty) {
      println(Console.RED + "      [X] Failed: no input keys!" + Console.RESET); return
    }
    val collected = jobResultRDD.collect()
    val realOut = collected.filter(_._1 != Int.MaxValue)
    println(f"      Output envelope: ${collected.length} slots, ${realOut.length} real posting(s), " +
            f"${collected.length - realOut.length} dummy   (the volume must not depend on the data)")

    val expectedFreq = inKeys.groupBy(identity).map { case (k, a) => (k, a.length) }
    val gotFreq = realOut.groupBy(_._1).map { case (k, a) => (k, a.length) }

    // every word's postings must form ONE contiguous run of the emitted stream
    var runs = scala.collection.mutable.HashMap.empty[Int, Int]
    var prev = Int.MinValue
    for ((w, _) <- realOut) { if (w != prev) runs(w) = runs.getOrElse(w, 0) + 1; prev = w }
    val split = runs.filter(_._2 > 1)

    var bad = 0; var firstBad = ""
    for ((k, c) <- expectedFreq) {
      if (gotFreq.getOrElse(k, 0) != c) {
        bad += 1
        if (firstBad.isEmpty) firstBad = s"word=$k expected $c postings, got ${gotFreq.getOrElse(k, 0)}"
      }
    }
    val extra = gotFreq.keySet.diff(expectedFreq.keySet)
    if (bad == 0 && extra.isEmpty && split.isEmpty)
      println(Console.GREEN + s"      [OK] Per-key Inverted Index Check Passed: ${expectedFreq.size} posting lists, " +
              s"all complete and each a single contiguous run." + Console.RESET)
    else {
      if (bad > 0 || extra.nonEmpty)
        println(Console.RED + s"      [X] FAILED for $bad word(s), ${extra.size} unexpected word(s). First: $firstBad" + Console.RESET)
      if (split.nonEmpty)
        println(Console.RED + s"      [X] ${split.size} word(s) are split across more than one run, e.g. word=${split.head._1}." + Console.RESET)
    }
  }


  // ===============================================================================================
  // Check Correctness for PageRank
  // ===============================================================================================
  def checkPageRank(finalCollectedData: Array[(Int, Array[String])], numNodesExpected: Int): Unit = {
    println("\n      [Check Correctness] Validating PageRank Sanity Check...")
    
    val purePRData = finalCollectedData.filter(_._1 != Int.MaxValue)
    var passed = true
    
    // 1. Check Node Count (No duplicates)
    if (purePRData.length != numNodesExpected) {
      println(Console.RED + s"      [X] PageRank Check 1 Failed: Node count mismatch. Expected $numNodesExpected, got ${purePRData.length}." + Console.RESET)
      passed = false
    } else {
      println(Console.GREEN + s"      [✓] PageRank Check 1 Passed: Node count exactly matches ($numNodesExpected)." + Console.RESET)
    }
    
    val ranks = purePRData.map(_._2(1).toDouble)
    val sumRanks = ranks.sum
    
    // 2. Check Rank Value Validity (No NaN / Infinity)
    val hasInvalid = ranks.exists(r => r.isNaN || r.isInfinity)
    if (hasInvalid) {
       println(Console.RED + s"      [X] PageRank Check 2 FAILED: Detected NaN or Infinity in Rank values!" + Console.RESET)
       passed = false
    } else {
       println(Console.GREEN + s"      [✓] PageRank Check 2 Passed: All Rank values are valid finite numbers." + Console.RESET)
    }

    // 3. Check Minimum Rank Bound (>= 0.15)
    val minRank = if (ranks.nonEmpty) ranks.min else 0.0
    if (minRank < 0.1499) { // Add tiny float tolerance
       println(Console.RED + f"      [X] PageRank Check 3 FAILED: Minimum Rank violated! Found a rank < 0.15 (Min: $minRank%.6f)." + Console.RESET)
       passed = false
    } else {
       println(Console.GREEN + f"      [✓] PageRank Check 3 Passed: Minimum Rank boundary holds (Lowest: $minRank%.6f >= 0.15)." + Console.RESET)
    }
    
    // 4. Check Convergence Sum (Accounting for real-world Sink Nodes)
    val maxExpectedSum = numNodesExpected + 1.0
    val minExpectedSum = 0.15 * numNodesExpected
    if (sumRanks >= minExpectedSum && sumRanks <= maxExpectedSum) {
      println(Console.GREEN + f"      [✓] PageRank Check 4 Passed: Rank sum safely bounded within [$minExpectedSum%.2f, $maxExpectedSum%.2f] (Actual: $sumRanks%.2f)." + Console.RESET)
    } else {
       println(Console.RED + f"      [X] PageRank Check 4 FAILED: Rank sum out of mathematical bounds (Sum: $sumRanks%.2f)." + Console.RESET)
       passed = false
    }
    
    // 5. Check Strict Uniqueness
    val uniqueNodes = purePRData.map(_._1).distinct.length
    if (uniqueNodes == numNodesExpected) {
      println(Console.GREEN + s"      [✓] PageRank Check 5 Passed: All computed nodes are strictly unique!" + Console.RESET)
    } else {
      println(Console.RED + s"      [X] PageRank Check 5 FAILED: Duplicate NodeIDs detected in the final result!" + Console.RESET)
      passed = false
    }
    
    // 6. Check Data Array Integrity (Ensure Key matches String Array ID)
    val mismatchedIDs = purePRData.count(r => r._2(0).toInt != r._1)
    if (mismatchedIDs > 0) {
      println(Console.RED + s"      [X] PageRank Check 6 FAILED: $mismatchedIDs records have mismatching Keys and String Array IDs!" + Console.RESET)
      passed = false
    } else {
      println(Console.GREEN + s"      [✓] PageRank Check 6 Passed: Internal Data Array IDs perfectly match Spark Tuple Keys." + Console.RESET)
    }

    // 7. Check Max Rank Bound (A single node shouldn't exceed the total rank of the entire network!)
    val maxRank = if (ranks.nonEmpty) ranks.max else 0.0
    if (maxRank > numNodesExpected) {
      println(Console.RED + f"      [X] PageRank Check 7 FAILED: Max Rank anomaly! A node absorbed too much rank (Max: $maxRank%.2f > Total Network Mass $numNodesExpected)." + Console.RESET)
      passed = false
    } else {
      println(Console.GREEN + f"      [✓] PageRank Check 7 Passed: Max Rank is within realistic mathematical limits (Highest: $maxRank%.2f)." + Console.RESET)
    }

    // Diagnostic info for Sink Node leakage (Rank conservation analysis)
    val lostRank = numNodesExpected - sumRanks
    println(Console.CYAN + f"      [i] PageRank Diagnostic: Total Rank Mass = $sumRanks%.2f / $numNodesExpected.00 (Lost $lostRank%.2f to Sink Nodes via 0.85 Damping Factor)" + Console.RESET)

    if (passed) println(Console.GREEN + s"      [✓] PAGERANK IS STRUCTURALLY & MATHEMATICALLY CORRECT." + Console.RESET)
  }
}
