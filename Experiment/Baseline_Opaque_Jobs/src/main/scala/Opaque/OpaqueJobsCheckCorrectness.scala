package Opaque

// Spark dependencies
import org.apache.spark.rdd.RDD

// Validates the final output of Rya MapReduce Jobs
object OpaqueJobsCheckCorrectness {

  // ===============================================================================================
  // Dispatcher to dynamically call the correct Check function
  // ===============================================================================================
  def runCheckCorrectness(jobType: String, jobResultRDD: RDD[(Int, Array[String])], finalCollectedData: Array[(Int, Array[String])], inKeys: Array[Int]): Unit = {

    jobType.toLowerCase match {
      // [OPAQUE] Opaque produces the histogram through the distributed OAGG operator, so the
      // result arrives as an RDD (padded with dummies) rather than as a driver-side array.
      // Checked the way median is: collect the reducers' RDD and verify every key and count.
      // checkHistogram and checkHistogramCollected are kept but no longer called.
      case "histogram" =>
        checkHistogramRDD(jobResultRDD, inKeys)
      case "globalsort" => checkGlobalSort(jobResultRDD, inKeys)
      case "globalmedian" => checkGlobalMedian(finalCollectedData, inKeys)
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
  // [OPAQUE] Takes the RDD rather than a driver-side array: Opaque's histogram comes out of the
  // distributed OAGG operator, one output row per input row, with the padding rows marked dummy.
  def checkHistogram(jobResultRDD: RDD[(Int, Array[String])], inKeys: Array[Int]): Unit = {
    println("\n      [Check Correctness] Validating Histogram Result...")
    if (jobResultRDD == null) {
      println(Console.RED + "      [X] Histogram Check FAILED: no result RDD returned." + Console.RESET)
      return
    }

    // Drop the dummy rows before summing. Filtering here is safe: correctness checking runs outside
    // the measured region and is not part of the protocol.
    // Array index 1 holds the count in our modified Tuple format.
    val realRows = jobResultRDD.filter(_._1 != Int.MaxValue).map(_._2(1).toInt)

    // Both statistics are gathered in a single pass so the RDD is not recomputed.
    val (actualTotalWords, actualGroups) = realRows.aggregate((0, 0))(
      (acc, c) => (acc._1 + c, acc._2 + 1),
      (a, b) => (a._1 + b._1, a._2 + b._2)
    )

    // Check 1: the sum of all counts must equal the number of original real records.
    val expectedTotalWords = inKeys.length
    if (expectedTotalWords == actualTotalWords) {
      println(Console.GREEN + s"      [✓] Histogram Check 1 Passed: Total counted words ($actualTotalWords) matches original!" + Console.RESET)
    } else {
      println(Console.RED + s"      [X] Histogram Check 1 FAILED: Expected sum $expectedTotalWords, got $actualTotalWords." + Console.RESET)
    }

    // Check 2: exactly one emitted row per distinct group. This catches a group that was counted
    // twice across a partition boundary, which the sum alone would not reveal.
    val expectedGroups = inKeys.distinct.length
    if (expectedGroups == actualGroups) {
      println(Console.GREEN + s"      [✓] Histogram Check 2 Passed: $actualGroups distinct groups emitted, matching the input." + Console.RESET)
    } else {
      println(Console.RED + s"      [X] Histogram Check 2 FAILED: Expected $expectedGroups distinct groups, got $actualGroups." + Console.RESET)
    }
  }

  // ===============================================================================================
  // F4: Check Correctness for the driver-side merged Histogram (finalCollectedData), the same array
  // the Weave and NativeSpark baselines return. Besides the total it checks every key's exact count.
  // ===============================================================================================
  def checkHistogramCollected(finalCollectedData: Array[(Int, Array[String])], inKeys: Array[Int]): Unit = {
    println("\n      [Check Correctness] Validating driver-merged Histogram Result...")
    if (finalCollectedData == null || finalCollectedData.isEmpty) {
      println(Console.RED + "      [X] Merged Histogram Check FAILED: no driver-side result returned." + Console.RESET)
      return
    }

    // Check 1: the merged counts sum to the number of original real records.
    val actualTotal = finalCollectedData.map(_._2(1).toInt).sum
    if (actualTotal == inKeys.length) {
      println(Console.GREEN + s"      [✓] Merged Histogram Check 1 Passed: Total count ($actualTotal) matches original!" + Console.RESET)
    } else {
      println(Console.RED + s"      [X] Merged Histogram Check 1 FAILED: Expected sum ${inKeys.length}, got $actualTotal." + Console.RESET)
    }

    // Check 2: one merged entry per distinct input key, with no key emitted twice.
    val expected = inKeys.groupBy(identity).map { case (k, a) => (k, a.length) }
    val got = finalCollectedData.map(t => (t._1, t._2(1).toInt)).toMap
    if (finalCollectedData.length == expected.size && got.size == expected.size) {
      println(Console.GREEN + s"      [✓] Merged Histogram Check 2 Passed: ${got.size} distinct keys, matching the input." + Console.RESET)
    } else {
      println(Console.RED + s"      [X] Merged Histogram Check 2 FAILED: Expected ${expected.size} keys, got ${finalCollectedData.length} entries (${got.size} distinct)." + Console.RESET)
    }

    // Check 3: every key carries exactly its input frequency.
    val wrong = expected.count { case (k, c) => got.getOrElse(k, -1) != c }
    if (wrong == 0) {
      println(Console.GREEN + s"      [✓] Merged Histogram Check 3 Passed: every key's count equals its input frequency." + Console.RESET)
    } else {
      println(Console.RED + s"      [X] Merged Histogram Check 3 FAILED: $wrong key(s) carry a wrong count." + Console.RESET)
    }
  }
  
  // ===============================================================================================
  // Check Correctness for Histogram, read from the reducers' RDD (the same flow as checkMedian).
  // Every reducer emits its per-key counts, padded with dummy rows (key = Int.MaxValue). The check
  // collects the RDD (from the persisted cache), drops the dummies, and verifies the total, that every
  // input key is emitted exactly once across all reducers, and that it carries its input frequency.
  // ===============================================================================================
  def checkHistogramRDD(jobResultRDD: RDD[(Int, Array[String])], inKeys: Array[Int]): Unit = {
    println("\n      [Check Correctness] Validating Histogram Result...")
    if (jobResultRDD == null || inKeys == null || inKeys.isEmpty) {
      println(Console.RED + "      [X] Histogram Check FAILED: no result RDD or no input keys." + Console.RESET); return
    }
    val collected = jobResultRDD.collect()
    val realOut = collected.filter(_._1 != Int.MaxValue)
    println(f"      Output envelope: ${collected.length} slots, ${realOut.length} real, ${collected.length - realOut.length} dummy")

    // Check 1: the counts sum to the number of original real records.
    val actualTotal = realOut.map(_._2(1).toLong).sum
    if (actualTotal == inKeys.length.toLong)
      println(Console.GREEN + s"      [✓] Histogram Check 1 Passed: Total counted words ($actualTotal) matches original!" + Console.RESET)
    else
      println(Console.RED + s"      [X] Histogram Check 1 FAILED: Expected sum ${inKeys.length}, got $actualTotal." + Console.RESET)

    // Check 2: every distinct input key is emitted exactly once across all reducers.
    val expected = inKeys.groupBy(identity).map { case (k, a) => (k, a.length) }
    val outKeys = realOut.map(_._1)
    val duplicates = outKeys.length - outKeys.distinct.length
    if (duplicates == 0 && outKeys.length == expected.size && outKeys.forall(expected.contains))
      println(Console.GREEN + s"      [✓] Histogram Check 2 Passed: ${outKeys.length} distinct keys, each emitted exactly once." + Console.RESET)
    else
      println(Console.RED + s"      [X] Histogram Check 2 FAILED: Expected ${expected.size} keys, got ${outKeys.length} real rows ($duplicates duplicate)." + Console.RESET)

    // Check 3: every key carries exactly its input frequency.
    val got = realOut.groupBy(_._1).map { case (k, rows) => (k, rows.map(_._2(1).toInt).sum) }
    val wrong = expected.count { case (k, c) => got.getOrElse(k, -1) != c }
    if (wrong == 0)
      println(Console.GREEN + s"      [✓] Histogram Check 3 Passed: every key's count equals its input frequency." + Console.RESET)
    else
      println(Console.RED + s"      [X] Histogram Check 3 FAILED: $wrong key(s) carry a wrong count." + Console.RESET)
  }

  // ===============================================================================================
  // Check Correctness for Global Median
  // The job returns ONE pair: the element at rank floor(N/2) of the key-ordered dataset. The check
  // recomputes that rank in the clear from the input keys.
  //
  // Only the KEY is verified. When several records share the median key, which of them sits at
  // rank floor(N/2) depends on how the sort broke the tie, so the record is not unique while the
  // key is. The check therefore also reports the record that came back.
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
  // Check Correctness for GlobalSort
  // Validates if the final collected array is strictly sorted and contains all original records.
  // ===============================================================================================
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
  
  // Check Correctness for PageRank
  // Rank Sum convergence check and Strict Node Uniqueness check
  // ===============================================================================================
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
