package SortAlignVsSODASparkClusters

// Correctness check of Sort+Align's local histograms (HIST_END=local), run on the driver after the
// timer has stopped (client-side). The global histogram is checked by SODACheckCorrectness.checkGlobal.
object SortAlignCheckCorrectness {

  // Every node holds k counts; added up over the nodes they are the histogram of the input keys.
  def checkLocal(localHists: Array[(Int, Array[Int])], inKeys: Array[Int], k: Int): Boolean = {
    val truth = new Array[Long](k)
    inKeys.foreach(x => truth(x) += 1)
    val sum = new Array[Long](k)
    var errors = 0
    for ((w, h) <- localHists) {
      if (h.length != k) {
        if (errors < 10) println(Console.RED + s"      [X] Node $w holds ${h.length} counts, expected k = $k." + Console.RESET)
        errors += 1
      } else { var i = 0; while (i < k) { sum(i) += h(i); i += 1 } }
    }
    var i = 0
    while (i < k) {
      if (sum(i) != truth(i)) {
        if (errors < 10) println(Console.RED + s"      [X] Key $i: the local histograms add up to ${sum(i)}, expected ${truth(i)}." + Console.RESET)
        errors += 1
      }
      i += 1
    }
    if (errors == 0) println(Console.GREEN + s"      [✓] Sort+Align local histograms are CORRECT: ${localHists.length} nodes, k counts each, adding up to the input histogram." + Console.RESET)
    errors == 0
  }

  // Per node: nodes 0 .. numNodes-1 each occur once, and node w's local histogram is exactly the
  // histogram of ITS OWN partition (InputLayout: the key at global index i is on node i mod numNodes).
  // checkLocal above only checks the sum over the nodes.
  def checkLocalPerNode(localHists: Array[(Int, Array[Int])], inKeys: Array[Int], k: Int, numNodes: Int): Boolean = {
    val truth = SODACheckCorrectness.perNodeHistograms(inKeys, k, numNodes)
    var errors = 0
    def err(msg: String): Unit = { if (errors < 10) println(Console.RED + "      [X] " + msg + Console.RESET); errors += 1 }
    val nodes = localHists.map(_._1).sorted
    if (!nodes.sameElements(0 until numNodes)) err(s"Nodes ${nodes.mkString(",")}, expected 0..${numNodes - 1} once each.")
    for ((w, h) <- localHists if w >= 0 && w < numNodes) {
      if (h.length != k) err(s"Node $w holds ${h.length} counts, expected k = $k.")
      else {
        var i = 0
        while (i < k) {
          if (h(i) != truth(w)(i)) err(s"Node $w, key $i: local count ${h(i)}, its partition holds ${truth(w)(i)}.")
          i += 1
        }
      }
    }
    if (errors == 0) println(Console.GREEN + s"      [✓] Sort+Align local histograms per node are CORRECT: node w holds the histogram of its own partition (w = 0..${numNodes - 1})." + Console.RESET)
    errors == 0
  }
}
