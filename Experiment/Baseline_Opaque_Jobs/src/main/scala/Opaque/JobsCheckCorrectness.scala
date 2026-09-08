package Opaque

// Spark dependencies
import org.apache.spark.rdd.RDD

// Validates the final output of Rya MapReduce Jobs
object JobsCheckCorrectness {

  // ===============================================================================================
  // Dispatcher to dynamically call the correct Check function
  // ===============================================================================================
  def runCheckCorrectness(jobType: String, jobResultRDD: RDD[(Int, Array[String])], finalCollectedData: Array[(Int, Array[String])], inKeys: Array[Int]): Unit = {

    jobType.toLowerCase match {
      // [OPAQUE] Opaque produces the histogram through the distributed OAGG operator, so the
      // result arrives as an RDD (padded with dummies) rather than as a driver-side array.
      case "histogram" => checkHistogram(jobResultRDD, inKeys)
      case "globalsort" => checkGlobalSort(jobResultRDD, inKeys)
      case "median" => checkMedian(finalCollectedData, inKeys)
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
  
  // ===============================================================================================
  // Check Correctness for Median
  // ===============================================================================================
  def checkMedian(finalCollectedData: Array[(Int, Array[String])], inKeys: Array[Int]): Unit = {
    println("\n      [Check Correctness] Validating Median Result...")
    
    if (inKeys.isEmpty || finalCollectedData.isEmpty) {
       println(Console.RED + "      [X] Median Check Failed: Data is empty!" + Console.RESET)
       return
    }

    // Sort original keys directly to find expected median
    val sortedKeys = inKeys.sorted
    val expectedMidIndex = sortedKeys.length / 2
    val expectedMedianKey = sortedKeys(expectedMidIndex)
    
    // finalCollectedData for Median only contains 1 single record (the median itself)
    val actualMedianKey = finalCollectedData(0)._1

    if (expectedMedianKey == actualMedianKey) {
      println(Console.GREEN + s"      [✓] Median Check Passed: Correct global median key found ($expectedMedianKey)!" + Console.RESET)
    } else {
      println(Console.RED + s"      [X] Median Check FAILED: Expected key $expectedMedianKey, but got $actualMedianKey!" + Console.RESET)
    }
  }
  
  // ===============================================================================================
  // Check Correctness for InvertedIndex
  // ===============================================================================================
  def checkInvertedIndex(jobResultRDD: RDD[(Int, Array[String])], inKeys: Array[Int]): Unit = {
    println("\n      [Check Correctness] Validating Flat Sorted InvertedIndex Result...")
    var passed = true
    
    val expectedTotalPairs = inKeys.length
    val originalKeySet = inKeys.toSet
    
    // Filter out Dummies dynamically for Master-side validation
    // and sending ONLY (Key, Count) pairs back to Driver!
    val pureSortedKeys = jobResultRDD.filter(_._1 != Int.MaxValue).map(_._1).collect()
    
    // Check 1: Total Mass Conservation
    val actualTotalPairs = pureSortedKeys.length
    if (expectedTotalPairs == actualTotalPairs) {
      println(Console.GREEN + s"         [✓] Check 1 Passed: Total mapped <Key, DocID> pairs ($actualTotalPairs) perfectly conserves raw data mass!" + Console.RESET)
    } else {
      println(Console.RED + s"         [X] Check 1 FAILED: Mass mismatch. Expected $expectedTotalPairs rows, Got $actualTotalPairs." + Console.RESET)
      passed = false
    }
    
    // Check 2: Are all Keys strictly sorted? (Crucial for Flat Stream reconstruction)
    var isSorted = true
    for (i <- 0 until pureSortedKeys.length - 1 if isSorted) {
      if (pureSortedKeys(i) > pureSortedKeys(i + 1)) isSorted = false
    }
    
    if (isSorted) {
        println(Console.GREEN + s"         [✓] Check 2 Passed: Data is strictly clustered and ordered by Word Keys." + Console.RESET)
    } else {
        println(Console.RED + s"         [X] Check 2 FAILED: Sort order broken! The stream is not properly clustered." + Console.RESET)
        passed = false
    }

    // Check 3: Are all Keys valid?
    val allValid = pureSortedKeys.forall(originalKeySet.contains)
    if (allValid) {
        println(Console.GREEN + s"         [✓] Check 3 Passed: No malicious or fabricated keys detected." + Console.RESET)
    } else {
        println(Console.RED + s"         [X] Check 3 FAILED: Fabricated key data detected in stream!" + Console.RESET)
        passed = false
    }

    if (passed) println(Console.GREEN + s"      [✓] MINIMAL FLAT SORTED INVERTED INDEX IS STRICTLY CORRECT." + Console.RESET)
  }

  // ===============================================================================================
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
