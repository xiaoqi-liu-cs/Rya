package SortAlignVsSODASparkClusters

import SODACommon._

// =================================================================================================
// Correctness checks of the SODA protocol, run on the driver after the timer has stopped (client-side,
// as RyaCheckCorrectness):
//   checkStage1      HIST_END=local: every sender's buckets after BuildBuckets
//   checkSODAOutput  SODA's own output: every key that occurs is at its home node Hash(key) mod N,
//                    exactly once, with its global count, and no other key appears
//   checkGlobal      the global histogram of Step 1.5 equals the histogram of the input keys
// =================================================================================================
object SODACheckCorrectness {

  def checkSODAOutput(outputs: Array[(Int, Array[Long])], inKeys: Array[Int], k: Int, numNodes: Int): Boolean = {
    val truth = new Array[Int](k)
    inKeys.foreach(x => truth(x) += 1)
    val seen = new Array[Int](k)
    var errors = 0
    var sum = 0L
    for ((j, r) <- outputs; (key, c) <- compactedView(r, math.min(k, r.length)) if key >= 0) {
      if (SODAStage1.homeOf(key, numNodes) != j || truth(key) != c) {
        if (errors < 10) println(Console.RED + s"      [X] Node $j holds key $key with count $c " +
          s"(home ${SODAStage1.homeOf(key, numNodes)}, expected count ${truth(key)})." + Console.RESET)
        errors += 1
      }
      seen(key) += 1
      sum += c
    }
    var key = 0
    while (key < k) {
      if ((truth(key) > 0 && seen(key) != 1) || (truth(key) == 0 && seen(key) != 0)) {
        if (errors < 10) println(Console.RED + s"      [X] Key $key appears ${seen(key)} times in SODA's output." + Console.RESET)
        errors += 1
      }
      key += 1
    }
    if (sum != inKeys.length) {
      println(Console.RED + s"      [X] Sum of counts $sum, expected ${inKeys.length}." + Console.RESET)
      errors += 1
    }
    if (errors == 0) println(Console.GREEN + "      [✓] SODA output is CORRECT: every key is at its home node with its global count." + Console.RESET)
    errors == 0
  }

  // HIST_END=local: the stage-1 output, (sender, destination j, bucket j) for every sender.
  // Every sender has N buckets of one length; every valid record in bucket j has its home at node j;
  // a sender holds a key at most once as a valid record (its local aggregate); summed over the
  // senders, the valid counts are the histogram of the input keys. `decode` turns a bucket slot into
  // the record layout of SODACommon (released code: Packer.pkvRec).
  def checkStage1(buckets: Array[(Int, Int, Array[Long])], decode: Long => Long, inKeys: Array[Int],
                  k: Int, numNodes: Int): Boolean = {
    val truth = new Array[Long](k)
    inKeys.foreach(x => truth(x) += 1)
    val got = new Array[Long](k)
    var errors = 0
    def err(msg: String): Unit = { if (errors < 10) println(Console.RED + "      [X] " + msg + Console.RESET); errors += 1 }
    for ((s, rows) <- buckets.groupBy(_._1)) {
      if (rows.length != numNodes || rows.map(_._3.length).distinct.length != 1)
        err(s"Sender $s has ${rows.length} buckets of lengths ${rows.map(_._3.length).distinct.mkString(",")}.")
      val seen = scala.collection.mutable.HashSet.empty[Int]
      for ((_, j, b) <- rows; x <- b) {
        val r = decode(x)
        if (recValid(r) == 1L) {
          val key = recKey(r)
          if (SODAStage1.homeOf(key, numNodes) != j) err(s"Sender $s: key $key is in bucket $j, home ${SODAStage1.homeOf(key, numNodes)}.")
          if (!seen.add(key)) err(s"Sender $s: key $key appears twice as a valid record.")
          got(key) += recCount(r)
        }
      }
    }
    var key = 0
    while (key < k) {
      if (got(key) != truth(key)) err(s"Key $key: the senders' local counts add up to ${got(key)}, expected ${truth(key)}.")
      key += 1
    }
    if (errors == 0) println(Console.GREEN + "      [✓] Stage 1 (up to ODistribute) is CORRECT: every sender's local aggregate is in its home buckets and the counts add up." + Console.RESET)
    errors == 0
  }

  def checkGlobal(inKeys: Array[Int], globalHistogram: Array[Int]): Boolean = {
    val truth = new Array[Int](globalHistogram.length)
    inKeys.foreach(x => truth(x) += 1)
    var errors = 0
    var i = 0
    while (i < truth.length) {
      if (truth(i) != globalHistogram(i)) {
        if (errors < 10) println(Console.RED + s"      [X] Key $i: expected ${truth(i)}, found ${globalHistogram(i)}." + Console.RESET)
        errors += 1
      }
      i += 1
    }
    if (errors == 0) println(Console.GREEN + "      [✓] Global histogram is CORRECT." + Console.RESET)
    errors == 0
  }
}
