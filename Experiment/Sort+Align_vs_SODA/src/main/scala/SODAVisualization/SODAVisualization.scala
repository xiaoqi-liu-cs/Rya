package SODAVisualization

import java.io.{File, PrintWriter}

import SODACommon._

// =================================================================================================
// Sort+Align vs SODA, step by step, on a small input. Its own jar (SODAVisualization.jar), run by
// run_SODA_Visualization.sh, which also holds the input keys (INPUT_KEYS).
//
//   PART A  N nodes (default 2): SODA-Paper as in the Spark experiment (run_SortAlign_vs_SODA_Spark.sh).
//   PART B  one node: the ComputeOnly setting (run_SortAlign_vs_SODA_ComputeOnly.sh), Sort+Align and
//           SODA-Paper (N = 1) on all the keys.
//
// The algorithms are the harness's code. The files of this package are VERBATIM copies of the Spark
// harness's (src/main/scala/SortAlignVsSODASpark, package SortAlignVsSODASpark) with two kinds of change:
//   - the package line;
//   - print lines ending in "// [VIS]" between the statements of SODAStage1.paperStage1, ODistribute.run,
//     SODAStage2.paperStage2, SODALocalFilter (annotate, loadChunk, chunked) and SortAlign.runSortAlign.
//     Each one only calls the printer Vis below, which only reads the arrays it is given.
// SODAProtocol/SODAVersion.scala and Methods.scala hold only the objects SODAVersion / Methods (the rest of
// those harness files needs Spark). run_SODA_Visualization.sh checks all of this before every build.
// PART A follows the Spark harness without Spark: key i goes to node i mod N (InputLayout), stage 1 on
// every node, node i's bucket j goes to node j, stage 2 on every node, then the HIST_END=global end of
// the harness (the driver OMerges the R_j into the dense H, SODAGlobalHistogram.assemble).
// PART B follows ComputeOnlyBenchmark: every method gets a copy of all the keys and ends with the dense H.
// =================================================================================================

// The printer the [VIS] lines call. It only reads the arrays it is given; the state it keeps (node id,
// snapshots for the explanations) is its own.
object Vis {
  private val C = Console
  var node: Int = 0
  var numNodes: Int = 1
  var allChunks: Boolean = false
  // Sizes seen in the last SODA run, for the one-node summary.
  var lastL: Int = 0
  var lastLen: Int = 0
  var lastNumChunks: Int = 0
  var lastCnt: Int = 0
  var lastOdRounds: Int = 0

  // ------------------------------------------ layout ------------------------------------------
  def banner(lines: String*): Unit = {
    val bar = "#" * 100
    println(C.MAGENTA + "\n\n" + bar + "\n" + bar)
    lines.foreach(l => println(f"###   $l%-91s###"))
    println(bar + "\n" + bar + C.RESET)
  }
  def h1(s: String): Unit = println(C.MAGENTA + s"\n==================== $s ====================" + C.RESET)
  def h2(s: String): Unit = println(C.YELLOW + s"\n  -> $s" + C.RESET)
  // What the step does and why.
  def why(lines: String*): Unit = lines.foreach(l => println(C.CYAN + s"     | $l" + C.RESET))
  // What to notice in THIS input.
  def see(lines: String*): Unit = lines.foreach(l => println(C.GREEN + s"     * $l" + C.RESET))
  def green(s: String): Unit = println(C.GREEN + s + C.RESET)
  private def oneNode: Boolean = numNodes == 1

  // A count record (SODACommon layout), a padding record, or an empty slot.
  def rec(r: Long): String =
    if (r == PAD_REC) "pad"
    else if (r == EMPTY) "_"
    else if (recValid(r) == 1L) s"<K${recKey(r)},${recCount(r)}>"
    else s"<K${recKey(r)},inv>"
  def posStr(p: Long): String = if (p == Long.MaxValue) "bot" else p.toString
  def isValid(r: Long): Boolean = r != PAD_REC && r != EMPTY && recValid(r) == 1L
  def isInvalid(r: Long): Boolean = r != PAD_REC && r != EMPTY && recValid(r) == 0L

  // One row per slot "[i] item"; a run of 3 or more equal items is one row "[i..j] item x m".
  def rows(items: IndexedSeq[String], offset: Int = 0, indent: String = "      "): Unit = {
    var i = 0
    while (i < items.length) {
      var j = i
      while (j + 1 < items.length && items(j + 1) == items(i)) j += 1
      if (j - i >= 2) println(f"$indent[${i + offset}%3d..${j + offset}%3d] ${items(i)}  x${j - i + 1}")
      else for (t <- i to j) println(f"$indent[${t + offset}%3d] ${items(t)}")
      i = j + 1
    }
  }
  // The same on one line: "a b c x5".
  def inline(items: IndexedSeq[String]): String = {
    val sb = new StringBuilder
    var i = 0
    while (i < items.length) {
      var j = i
      while (j + 1 < items.length && items(j + 1) == items(i)) j += 1
      if (sb.nonEmpty) sb.append(' ')
      sb.append(items(i))
      if (j > i) sb.append(s" x${j - i + 1}")
      i = j + 1
    }
    sb.toString
  }
  private def countsOf(a: Array[Long]): String =
    a.filter(isValid).map(r => s"K${recKey(r)}:${recCount(r)}").mkString("  ")
  // d as a sum of powers of two, largest first: 46 -> "32 + 8 + 4 + 2".
  private def powers(d: Long): String =
    if (d == 0) "0" else (62 to 0 by -1).filter(b => ((d >>> b) & 1L) == 1L).map(b => (1L << b).toString).mkString(" + ")

  // ================================== SODA, stage 1 (Alg. 3 + Alg. 1) ==================================
  def step1Sorted(keys: Array[Int]): Unit = {
    h2("Step 1  (Alg. 3 L1)  OSort(P, _.key): sort this node's keys obliviously")
    println("      " + keys.map(k => s"K$k").mkString(" "))
    why("Equal keys become adjacent, so one scan can count every key.",
        "OSort is a bitonic sorting network: which two slots are compared/swapped depends only on the array length,",
        "never on the keys, so the memory accesses reveal nothing about the keys.")
  }

  def step2Scan(recs: Array[Long]): Unit = {
    h2("Step 2  (Alg. 3 L2)  aggregation scan: the LAST record of every run of equal keys holds the run length;")
    println(C.YELLOW + "                         the other records are marked invalid" + C.RESET)
    rows(recs.map(rec))
    see(s"Local (partial) counts of this node: ${countsOf(recs)}")
    why(s"Nothing is removed: all |P| = ${recs.length} records stay. Removing the invalid ones would leave exactly one record per",
        s"distinct key (here ${recs.count(isValid)}), i.e. it would reveal how many distinct keys this node has.",
        "The invalid records travel on as decoys.")
  }

  def step3Buckets(data: Array[Long], pk: Packer, N: Int): Unit = {
    h2("Step 3  (Alg. 3 L3-8)  choose a destination bucket (= destination node) for every record")
    rows(data.indices.map { i =>
      val r = pk.bikRec(data(i))
      val b = pk.bikBucket(data(i))
      f"${rec(r)}%-11s -> bucket $b  " +
        (if (recValid(r) == 1L) s"(valid:   Hash(K${recKey(r)}) mod $N = $b, the home node of K${recKey(r)})"
         else s"(invalid: Hash(K${recKey(r)}||nonce=$i) mod $N = $b, looks random)")
    })
    if (oneNode)
      why("N = 1: Hash(.) mod 1 = 0, so every record goes to bucket 0, i.e. stays on this node.")
    else {
      why("A valid record must go to the home node of its key, Hash(key) mod N: then the partial counts of one key from",
          "all nodes meet on one node. An invalid record picks its bucket by Hash(key||nonce), nonce = its index, i.e.",
          "at random. So even a very frequent key does not make its home bucket larger: its extra records are spread",
          "at random, and every bucket gets about |P|/N records whatever the key distribution is.")
      for (b <- 0 until N) {
        val in = data.filter(x => pk.bikBucket(x) == b).map(pk.bikRec)
        see(s"bucket $b (to node $b): ${in.count(isValid)} valid + ${in.count(isInvalid)} invalid = ${in.length} records")
      }
    }
  }

  def step4L(n: Int, N: Int, kPad: Double, l: Int, data: Array[Long], pk: Packer): Unit = {
    h2(f"Step 4  (Alg. 1 L2)  bucket size l = |P|/N + k*sqrt(|P|/N) = $n/$N + ${kPad}%.0f*sqrt(${n.toDouble / N}%.2f) -> l = $l (rounded up)")
    why("Every bucket is padded to the same size l, so every node sends the same amount to every node and nobody can",
        s"tell which bucket holds more real records. The second term ${kPad.toInt}*sqrt(|P|/N) is the safety margin: a bucket",
        "never overflows as long as it gets <= l records (SODA's k = 20: failure probability about 2e-57).",
        "On a tiny input this margin is much larger than |P|/N, so most slots of a bucket are pads; in the experiments",
        "|P|/N is large and the margin is about 1% (e.g. |P|/N = 2^22: 20*2048 = 40960 extra slots).")
    val per = (0 until N).map(b => data.count(x => pk.bikBucket(x) == b))
    see(s"records per bucket: ${per.mkString(", ")}, all <= l = $l (the code stops on an overflow; the paper re-runs)")
    if (oneNode) see("N = 1: the bucket is never sent, but the algorithm still pads it to l (and later filters the pads out):",
                     "that is SODA's cost on one node.")
    lastLen = l
  }

  def step5Sorted(data: Array[Long], pk: Packer): Unit = {
    h2("Step 5  (Alg. 1 L3)  OSort(P, (bucket, valid, key)): sort again, by bucket, valid records first, then by key")
    rows(data.map(x => f"${rec(pk.bikRec(x))}%-11s bucket ${pk.bikBucket(x)}"))
    why("Now the records of one bucket are adjacent, valid ones first (by key), then the invalid ones,",
        "so one scan can number the records inside every bucket.")
  }

  def step6Positions(pos: Array[Long], payload: Array[Long], n: Int, l: Int): Unit = {
    h2(s"Step 6  (Alg. 1 L4-9)  target slot of every record: pos = b*l + (its rank inside bucket b), l = $l")
    rows((0 until n).map(i => f"${rec(payload(i))}%-11s slot $i%2d -> pos ${pos(i)}  (bucket ${pos(i) / l}, rank ${pos(i) % l})"))
    why("One scan with cmov (a conditional move, no branch): at the first record of a new bucket b the counter is set",
        s"to b*l, otherwise it is incremented. So bucket 0 gets 0, 1, 2, ...; bucket 1 starts at l = $l.")
    if (oneNode) see("N = 1: there is only bucket 0, so pos = slot for every record.")
  }

  def step7Padded(n: Int, L: Int): Unit = {
    h2(s"Step 7  (Alg. 1 L10)  pad P with ${L - n} pad records to length l*N = $L (their pos = PAD: no target)")
    lastL = L
  }

  // ---------------------------------- ODistribute (Alg. 1 L11) ----------------------------------
  private var odSlot: Map[Long, Int] = Map.empty      // target pos -> current slot of that record
  private var odRounds = 0
  // The long explanations of ODistribute and of OLocalFilter are printed once, at their first use.
  private var odExplained = false
  private var filterExplained = false

  def odStart(pos: Array[Long], payload: Array[Long], L: Int, firstLen: Int): Unit = {
    val rounds = Iterator.iterate(firstLen)(_ >>> 1).takeWhile(_ >= 1).toList
    lastOdRounds = rounds.length
    odRounds = 0
    h2(s"Step 8  (Alg. 1 L11)  ODistribute(P, _.pos): move every record to slot pos (Krastnikov et al.), round by round")
    if (odExplained) why(s"(How ODistribute works: see its first use above. Here: ${rounds.length} rounds, len = ${rounds.mkString(", ")}.)")
    else why("Why not just cut the sorted array of Step 5 into pieces of l slots? Because bucket b's records do not start at",
        "slot b*l: after Step 5 bucket 1 starts right after the c0 records of bucket 0 (c0 = how many records chose",
        "bucket 0). Every bucket must leave the node as exactly l slots (its records, then pads), so the records of",
        "bucket b have to move from slot c0+...+c(b-1) to slot b*l.",
        "Why not a plain copy out[pos(i)] = P[i]? Its write address depends on pos(i), i.e. on c0, c1, ...: the memory",
        "access pattern would reveal how many records chose each bucket, which depends on the keys (e.g. on how many",
        "distinct keys hash to each node). The padding to l hides these sizes on the network; ODistribute hides them",
        "in memory as well.",
        "How it works: the real records are at the front, in increasing pos order, each with pos >= its slot.",
        s"For len = ${rounds.mkString(", ")}: for i = L-len-1 down to 0: if the record in slot i is real and",
        "pos - i >= len, swap slots i and i+len. The swap is a masked swap executed for EVERY pair (i, i+len), so the",
        "access pattern is the same for every input. In effect every record covers its distance d = pos - slot in",
        "binary: it jumps len in round len iff that bit of d is set. Going from right to left inside a round makes sure",
        "the slot it jumps to is free (a pad, or a record that has already moved further right in this round).",
        s"Cost: ${rounds.length} rounds, (L - len) compare-and-swaps each: O(L log L).")
    odExplained = true
    println(s"      Before round 1 (L = $L slots): every real record, its slot, its target pos and the jumps it will make")
    val real = (0 until L).filter(i => pos(i) != ODistribute.PAD)
    real.foreach { i =>
      val d = pos(i) - i
      println(f"        ${rec(payload(i))}%-11s slot $i%3d -> pos ${pos(i)}%3d   distance $d%3d = ${powers(d)}")
    }
    if (real.forall(i => pos(i) == i)) see("Every record is already at its target (distance 0): no record will move,",
                                           "but every round still runs all its compare-and-swaps.")
    odSlot = real.map(i => pos(i) -> i).toMap
  }

  def odRound(len: Int, pos: Array[Long], payload: Array[Long], L: Int): Unit = {
    odRounds += 1
    val now = (0 until L).filter(i => pos(i) != ODistribute.PAD).map(i => pos(i) -> i).toMap
    val moved = now.filter { case (t, s) => odSlot.get(t).exists(_ != s) }.toSeq.sortBy(_._1)
    println(f"      round $odRounds (len = $len%3d): ${L - len}%3d compare-and-swaps on the pairs (i, i+$len), i = ${L - len - 1} down to 0; " +
            (if (moved.isEmpty) "no record moves" else s"${moved.length} record(s) jump $len slots"))
    moved.foreach { case (t, s) => println(f"         ${rec(payload(s))}%-11s (pos $t%3d): slot ${odSlot(t)}%3d -> $s%3d") }
    odSlot = now
  }

  def step8Distributed(pos: Array[Long], payload: Array[Long], l: Int, N: Int): Unit = {
    println("      After ODistribute:")
    for (b <- 0 until N) {
      green(s"      bucket $b: slots ${b * l}..${b * l + l - 1}" + (if (oneNode) "" else s", to node $b"))
      rows((b * l until (b + 1) * l).map(s => rec(payload(s))), offset = b * l, indent = "        ")
    }
    why("Every bucket is now l slots: valid records (by key), invalid records, then pads. It is an ascending run,",
        "which the OMerge of stage 2 relies on.")
  }

  def step9Chunks(l: Int, N: Int): Unit =
    h2(s"Step 9  (Alg. 1 L12)  cut P into N = $N bucket(s) of exactly l = $l slots; bucket j goes to node j")

  // ======================================= SODA, stage 2 =======================================
  private var merged: Array[Long] = null

  def step10Received(received: Array[Array[Long]]): Unit = {
    h2(s"Step 10 (Sec. 4.2)  node $node received ${received.length} bucket(s), one from every node " +
       s"(${received.map(_.length).mkString(" + ")} = ${received.map(_.length).sum} slots)")
    received.zipWithIndex.foreach { case (bk, i) => println(s"      from node $i: " + inline(bk.map(rec))) }
    if (oneNode) why("N = 1: the node keeps its only bucket; there is no communication.")
    else why(s"The partial counts of every key whose home is node $node have now arrived here, from all nodes,",
             "but they are still spread over different buckets.")
  }

  def step11Merged(D: Array[Long], ends: Array[Int]): Unit = {
    h2(s"Step 11 (Sec. 4.4 stage 2, README D2)  OMerge the ${ends.length - 1} received sorted bucket(s) into one sorted array")
    rows(D.map(rec))
    merged = D.clone()
    if (oneNode) why("N = 1: one sorted run, nothing to merge (OMerge returns at once).")
    else why("Every bucket is already ascending (Step 8), so a bitonic MERGE network is enough, cheaper than a full sort.",
             "Afterwards the valid records of one key are adjacent. The paper's Sec. 4.4 only says \"a single scan\"; the",
             "records of a key come from different senders, so they must be merged first (README D2; the released code",
             "merges too).")
  }

  def step12Scan(D: Array[Long]): Unit = {
    h2("Step 12 (Sec. 4.4 stage 2)  aggregation scan: two adjacent valid records of the same key -> the later one")
    println(C.YELLOW + "                                  gets the sum, the earlier one becomes invalid" + C.RESET)
    rows(D.map(rec))
    if (merged != null) {
      merged.filter(isValid).groupBy(recKey).toSeq.sortBy(_._1).foreach { case (key, rs) =>
        if (rs.length > 1) see(s"K$key: ${rs.map(recCount).mkString(" + ")} = ${rs.map(recCount).sum}  (partial counts from ${rs.length} nodes)")
        else see(s"K$key: ${rs.map(recCount).sum}  (one valid record only: nothing to add)")
      }
    }
    if (oneNode) why("N = 1: stage 1 already counted all copies of every key on this node, so there is nothing to add.")
    else why("Now every key has one valid record, holding its total over all nodes.")
  }

  def step13Annotate(D: Array[Long], pos: Array[Long], cnt: Long): Unit = {
    h2("Step 13 (Alg. 2 L2-6)  OLocalFilter, part 1: number the valid records 0, 1, 2, ... (their index in the output R)")
    rows(D.indices.map(i => f"${rec(D(i))}%-11s pos ${posStr(pos(i))}"))
    why(s"There are ${D.length} slots but only cnt = $cnt valid records. OLocalFilter (Alg. 2) extracts them obliviously into",
        s"the output array R of |R| = cnt = $cnt slots. cnt = the number of keys this node is responsible for; SODA's",
        "security definition allows revealing the output size cnt. Invalid records and pads get pos = bot (none).")
    lastCnt = cnt.toInt
  }

  // Alg. 2 L7-21. A chunk's lines are printed when the chunk changes R (or with VIS_ALL_CHUNKS=true);
  // a run of chunks that do not change R is summarized in one line.
  private val chunkBuf = scala.collection.mutable.ArrayBuffer[String]()
  private var prevR: Array[Long] = null
  private var quietFrom = -1
  private var quietTo = -1
  private var curChunk = 0

  private def chunkItems(cm: Array[Long], cp: Array[Long]): IndexedSeq[String] =
    cm.indices.map(t => s"${rec(cp(t))}@${posStr(cm(t))}")

  private def flushQuiet(): Unit = if (quietFrom >= 0) {
    println(s"      chunks $quietFrom..$quietTo: no valid record. Their invalid records / pads only take positions 0..start-1")
    println( "                   (already filled in R), so R does not change.")
    quietFrom = -1
  }

  def step14Start(cnt: Int, dLen: Int, numChunks: Int): Unit = {
    lastNumChunks = numChunks
    h2(s"Step 14 (Alg. 2 L7-21)  OLocalFilter, part 2: R = [_ x $cnt]; cut D into $numChunks chunk(s) of |R| = $cnt slots")
    if (filterExplained) why("(How the chunks work: see the first OLocalFilter above. Per chunk: L9 load, L10-17 placeholders,",
                             " L18 sort by pos, L19-21 copy into R.)")
    else why(s"Instead of sorting all of D (${dLen} slots), Alg. 2 sorts one chunk of cnt slots at a time and copies the",
        "chunk's valid records into R. Every chunk does four things:",
        "  L9     load the chunk (the last one is filled up with empty slots _, README D3);",
        "  L10-17 the chunk's valid records already have their pos. Earlier chunks have filled R[0..start-1], so the",
        "         chunk's invalid records take the positions 0..start-1, one each (placeholders, never copied);",
        "         start = the number of valid records in all earlier chunks;",
        "  L18    sort the chunk by pos: thanks to the start placeholders, the valid record with pos = j lands at index j;",
        "  L19-21 for every j: if R[j] is still empty and chunk[j] has a position, cmov chunk[j] into R[j].",
        "Notation x@p: record x with pos p. After L18 the code keeps a record without a position as an empty slot (_@bot),",
        "and a placeholder keeps only its invalid mark (<inv>: its key and count are dropped by the packed sort).",
        "Neither is ever copied into R.",
        "Oblivious: the number of chunks and their size depend only on |D| and cnt; every chunk loads, fills, sorts and",
        "copies all its slots with cmov, whatever they contain.")
    filterExplained = true
    if (!allChunks) why("Below: only the chunks that change R; the others are summarized (VIS_ALL_CHUNKS=true prints all).")
    prevR = Array.fill[Long](cnt)(EMPTY)
    quietFrom = -1
  }

  def chunkLoaded(base: Int, chunk: Int, start: Long, cm: Array[Long], cp: Array[Long]): Unit = {
    curChunk = base / chunk
    chunkBuf.clear()
    chunkBuf += s"      chunk $curChunk  (D[$base..${base + chunk - 1}], start = $start: " +
                (if (start == 0) "R is still empty)" else s"R[0..${start - 1}] already filled by earlier chunks)")
    chunkBuf += "        L9     load        : " + inline(chunkItems(cm, cp))
  }

  def chunkFilled(cm: Array[Long], cp: Array[Long], start: Long, last: Long): Unit =
    chunkBuf += "        L10-17 placeholders: " + inline(chunkItems(cm, cp)) +
                (if (start == 0) "   (start = 0: no position to take" else s"   (invalid records took 0..${start - 1}") +
                s"; last valid pos = $last, next start = ${last + 1})"

  // After L18 an invalid record keeps only its invalid mark (the packed chunk sort drops its key and count).
  def chunkSorted(cm: Array[Long], cp: Array[Long]): Unit =
    chunkBuf += "        L18    sort by pos : " +
                inline(cm.indices.map(t => s"${if (isInvalid(cp(t))) "<inv>" else rec(cp(t))}@${posStr(cm(t))}"))

  def chunkCopied(R: Array[Long]): Unit = {
    val changed = !java.util.Arrays.equals(R, prevR)
    if (changed || allChunks) {
      flushQuiet()
      chunkBuf.foreach(s => if (s.startsWith("      chunk")) green(s) else println(s))
      println("        L19-21 copy into R: " + R.map(rec).mkString(" ") + (if (changed) "   <- R changed" else ""))
    } else {
      if (quietFrom < 0) quietFrom = curChunk
      quietTo = curChunk
    }
    prevR = R.clone()
  }

  def outputR(R: Array[Long]): Unit = {
    flushQuiet()
    h2(s"Output R_$node of node $node (|R| = ${R.length}): the total count of every key whose home is node $node, by key")
    rows(R.map(rec))
    if (!oneNode) why("This is SODA's output: the histogram is distributed, every node holds only the keys whose home it is.")
  }

  // ================================= Sort+Align (one node, PART B) =================================
  def saSorted(sorted: Array[Int]): Unit = {
    h2("Sort+Align step 1  OSORT over all the keys (the same sort as SODA's Step 1)")
    println("      " + sorted.map(k => s"K$k").mkString(" "))
  }

  def saScan(keys: Array[Int], counts: Array[Int]): Unit = {
    h2("Sort+Align step 2  linear scan: the last key of every run gets (key, run length); every other slot is a dummy")
    rows(keys.indices.map(i => if (keys(i) < 0) "dummy" else s"(K${keys(i)}, ${counts(i)})"))
    why("The same scan as SODA's Step 2 (SODA calls the dummies 'invalid'). All n slots stay.")
  }

  def saPacked(D: Array[Long], M: Array[Int]): Unit = {
    h2("Sort+Align step 3a  OALIGN step 1: pack [loc | count] with loc = key, and mark the real entries (M = 1)")
    rows(D.indices.map { i =>
      val loc = (D(i) >>> 32).toInt
      if (M(i) == 1) s"[loc ${loc} | count ${D(i).toInt}]  M=1" else "[loc MAX | count 0]  M=0 (dummy)"
    })
    why("loc is where the count must end up in the histogram: slot = key. A dummy gets loc = MAX.")
  }

  def saCompacted(D: Array[Long], k: Int): Unit = {
    h2("Sort+Align step 3b  OALIGN step 2: OCompact moves the real entries (M = 1) to the front, keeping their order")
    rows(D.indices.map { i =>
      val loc = (D(i) >>> 32).toInt
      if (loc == Int.MaxValue) "dummy" else s"[loc ${loc} | count ${D(i).toInt}]"
    })
    why("OCompact (Sasy et al.'s ORCompact) is an oblivious, order-preserving compaction: O(n log n), its pattern depends",
        "only on n. The entries are already in key order (the OSORT of step 1), so the front now holds the counts by key.")
  }

  def saRepacked(D: Array[Long]): Unit = {
    h2(s"Sort+Align step 4a  OALIGN step 3: keep the first k = ${D.length} slots, repack as [count | loc], dummies get count -1")
    rows(D.indices.map { i =>
      val cnt = (D(i) >>> 32).toInt
      if (cnt == -1) "dummy (count -1)" else s"[count $cnt | loc ${D(i).toInt}]"
    })
  }

  def saAligned(D: Array[Long]): Unit = {
    h2("Sort+Align step 4b  ReverseOCompact: every real entry moves right to slot = its loc (its key)")
    rows(D.indices.map { i =>
      val cnt = (D(i) >>> 32).toInt
      if (cnt == -1) "dummy (count -1)" else s"[count $cnt | loc ${D(i).toInt}]"
    })
    why("The compacted entries are in key order and an entry only moves right (to slot = key), which is exactly what a",
        "reverse compaction does obliviously (O(k log k)). No sort and no ODistribute are needed.",
        "On ONE node every key 0..k-1 occurs (k is the number of distinct keys), so the entries are already at their",
        "slots and nothing moves (the network still runs). On W nodes a node may miss some keys; then the entries",
        "after a missing key shift right and the missing key's slot stays a dummy, which becomes count 0.")
  }

  def saExtracted(H: Array[Int]): Unit = {
    h2("Sort+Align step 5  OALIGN step 4: read the counts: H[key] = count (0 for a dummy slot)")
    println("      " + H.indices.map(i => s"H[$i]=${H(i)}").mkString(" "))
    why("This is the dense histogram of this node. With W nodes, Rya adds the W local histograms slot by slot",
        "(treeAggregate); here the one node's histogram is already the global one.")
  }
}

object SODAVisualization {
  private val C = Console

  private def check(name: String, H: Array[Int], counts: Array[Int]): Boolean = {
    val ok = java.util.Arrays.equals(H, counts)
    println((if (ok) C.GREEN else C.RED) + s"      $name: H = [${H.mkString(", ")}]   equals the plain histogram: $ok" + C.RESET)
    ok
  }

  def main(args: Array[String]): Unit = {
    // INPUT_KEYS: the keys, separated by commas or spaces (run_SODA_Visualization.sh).
    val keys = sys.props.getOrElse("INPUT_KEYS", "").split("[,\\s]+").map(_.trim).filter(_.nonEmpty).map(_.toInt)
    val N = sys.props.getOrElse("NUM_WORKERS", "2").toInt
    val histFile = sys.props.getOrElse("HIST_FILE", "result_plot/SODA_visualization_hist.csv")
    Vis.allChunks = sys.props.getOrElse("VIS_ALL_CHUNKS", "false").trim.equalsIgnoreCase("true")

    require(keys.nonEmpty, "INPUT_KEYS is empty")
    require(keys.forall(_ >= 0), "keys must be non-negative")
    val counts = new Array[Int](keys.max + 1)
    keys.foreach(x => counts(x) += 1)
    val k = counts.count(_ > 0)
    require(counts.length == k, s"keys must be in [0, $k), k = the number of distinct keys; found key ${counts.length - 1}")
    val nTotal = keys.length
    val home = (0 until k).map(key => SODAStage1.homeOf(key, N))

    println("==================================================================================================")
    println("   Sort+Align vs SODA, step by step: the code of the experiments (SODA-Paper, Sort+Align)")
    println("==================================================================================================")
    println(s"[Config] input        : INPUT_KEYS, n = $nTotal keys, k = $k distinct keys")
    println(s"[Config] nodes N      : $N in PART A, 1 in PART B")
    println(s"[Config] padding k    : ${SODAStage1.K_PAD} (Alg. 1 L2, as in the experiments)")
    println(s"[Config] OSORT_IMPL   : ${sys.props.getOrElse("OSORT_IMPL", "padded")}")
    println(s"[Input] keys          : ${keys.map(x => s"K$x").mkString(" ")}")
    println(s"[Input] plain histogram (only to check the result; the algorithms never see it): " +
            (0 until k).map(x => s"K$x:${counts(x)}").mkString("  "))

    // =========================================== PART A ===========================================
    Vis.banner(s"PART A: N = $N NODES",
               "SODA-Paper as in the Spark experiment (run_SortAlign_vs_SODA_Spark.sh, HIST_END=global)")
    Vis.numNodes = N
    val parts = Array.tabulate(N)(w => keys.indices.filter(_ % N == w).map(keys).toArray)
    parts.zipWithIndex.foreach { case (p, w) =>
      println(s"[Input] node $w holds P$w (key i goes to node i mod N): ${p.map(x => s"K$x").mkString(" ")}") }

    Vis.h1("READ ME FIRST")
    Vis.why(
      "Goal: count how often every key occurs (the histogram). The keys are spread over N nodes; every node only",
      "  holds its own partition P.",
      s"SODA's idea: every key has a fixed HOME node = Hash(key) mod N. Here: ${(0 until k).map(x => s"K$x->node ${home(x)}").mkString(", ")}.",
      "  Every node counts its own keys (partial counts), sends every partial count to the key's home node, and the",
      "  home node adds them up. In the end every key's total is on its home node only.",
      "The difficulty (obliviousness): an attacker sees how much data goes between the nodes and which memory",
      "  addresses are touched. Sending \"K0:4\" straight to node 1 would reveal the key distribution. SODA:",
      "  (1) after counting it does not delete the extra records; it marks them invalid and keeps them as decoys;",
      "  (2) invalid records go to random nodes, so every bucket gets about |P|/N records;",
      "  (3) every bucket is padded to a fixed size l, so every node sends exactly l records to every node;",
      "  (4) every sort / move is an oblivious algorithm (OSort, ODistribute, OMerge), every condition a cmov.",
      "Three phases:",
      "  stage 1 (every node, Alg. 3 + Alg. 1 BuildBuckets): sort -> count -> choose buckets -> sort by bucket",
      "                                                      -> positions -> pad -> ODistribute -> cut into N buckets",
      "  exchange (Sec. 4.2): node i sends its bucket j to node j",
      "  stage 2 (every node, Sec. 4.4 + Alg. 2 OLocalFilter): merge the received buckets -> add the partial counts",
      "                                                      of each key -> remove the invalid records and the pads",
      "Notation:",
      "  <K3,2>    a valid record: key 3, count 2",
      "  <K3,inv>  an invalid record: an extra record of key 3 whose count is already in K3's valid record; never deleted",
      "  pad       a padding (dummy) record, only there to make a size fixed",
      "  _         an empty slot (e.g. a slot of the output R not written yet)",
      "  x@p       record x with target position p;  bot = no position",
      "  [a..b] x  xm   the m equal slots a..b")

    val pk = SODAStage1.packer(N, k, nTotal)
    val buckets = Array.tabulate(N) { w =>
      Vis.node = w
      Vis.h1(s"STAGE 1 on node $w  (|P$w| = ${parts(w).length}: ${parts(w).map(x => s"K$x").mkString(" ")})")
      SODAStage1.paperStage1(parts(w).clone(), N, pk, new Phases(SODAVersion.STEP_NAMES))
    }

    Vis.h1("EXCHANGE (Sec. 4.2): node i sends its bucket j to node j")
    println("      slots sent (rows = sender, columns = receiver):")
    println("                 " + (0 until N).map(j => f"to node $j%-4d").mkString)
    for (i <- 0 until N) println(f"      from node $i%-4d " + (0 until N).map(j => f"${buckets(i)(j).length}%-12d").mkString)
    Vis.why("On the network an attacker only sees: every node sends l records to every node. l depends only on |P| and N,",
            "not on the keys. Stage 1 inside every node is oblivious too, so nobody knows which slots are real records,",
            "which are decoys (invalid) and which are pads.")

    val outs = Array.tabulate(N) { j =>
      Vis.node = j
      Vis.h1(s"STAGE 2 on node $j  (home of ${(0 until k).filter(home(_) == j).map(x => s"K$x").mkString(", ")})")
      SODAStage2.paperStage2(Array.tabulate(N)(i => buckets(i)(j)), k, new Phases(SODAVersion.STEP_NAMES), nTotal)
    }

    Vis.h1("HIST_END=global (not part of SODA): the driver gathers the R_j and OMerges them into the dense H")
    outs.zipWithIndex.foreach { case (r, j) => println(s"      R_$j: ${r.map(Vis.rec).mkString(" ")}") }
    val H = SODAGlobalHistogram.assemble(outs, k)
    println(s"      H  : " + H.indices.map(i => s"H[$i]=${H(i)}").mkString(" "))
    Vis.why("SODA's own output ends with the R_j (one part per node). Rya's OALLOC needs the whole H (index = key), so",
            "the experiment (HIST_END=global) lets the driver merge the R_j: every R_j is sorted by key, so after OMerge",
            "H[key] is the key's total.")

    Vis.h1("PART A: CHECK")
    println("      key   SODA   plain   home node")
    for (x <- 0 until k)
      println(f"      K$x%-4d ${H(x)}%-6d ${counts(x)}%-7d node ${home(x)}  ${if (H(x) == counts(x)) "ok" else "WRONG"}")
    val homeOk = outs.zipWithIndex.forall { case (r, j) => r.forall(x => SODAStage1.homeOf(recKey(x), N) == j) }
    val okA = java.util.Arrays.equals(H, counts) && homeOk
    println((if (okA) C.GREEN else C.RED) +
            s"INTEGRITY CHECK (PART A): $nTotal keys -> counted ${H.sum}; every key at its home node; H equals the plain histogram: $okA" + C.RESET)
    Vis.why("What an attacker can see (public): the partition sizes |P_i| = " + parts.map(_.length).mkString(", ") +
              "; l slots between every pair of nodes;",
            s"  the output sizes |R_j| = ${outs.map(_.length).mkString(", ")} (the number of keys each node is home of; SODA allows this).",
            "  Everything else (which keys, how many of each, which record is real) stays hidden.")

    // =========================================== PART B ===========================================
    Vis.banner("PART B: ONE NODE",
               "the ComputeOnly setting (run_SortAlign_vs_SODA_ComputeOnly.sh): no Spark, no communication",
               "every method gets ALL the keys on one node and ends with the dense histogram H")
    Vis.numNodes = 1
    Vis.node = 0
    Vis.why("The ComputeOnly benchmark measures only the computation, as Rya's OHIST micro-benchmark does: the whole",
            s"input (here all n = $nTotal keys) is the key list of ONE node. Both methods run the same code as in the",
            "Spark experiment; SODA runs with N = 1, so its node keeps its only bucket (no exchange).")

    Vis.h1(s"PART B.1: Sort+Align on one node (n = $nTotal keys, k = $k)")
    val hSA = SortAlign.runSortAlign(keys.clone(), k, new Phases(Array.fill(Methods.NUM_STEPS)("")))

    Vis.h1(s"PART B.2: SODA-Paper on one node (N = 1, n = $nTotal keys, k = $k)")
    val pk1 = SODAStage1.packer(1, k, nTotal)
    val b1 = SODAStage1.paperStage1(keys.clone(), 1, pk1, new Phases(SODAVersion.STEP_NAMES))
    val r1 = SODAStage2.paperStage2(b1, k, new Phases(SODAVersion.STEP_NAMES), nTotal)
    val hSODA = SODAGlobalHistogram.assemble(Array(r1), k)
    Vis.h2("Dense H from R (SODAGlobalHistogram.assemble, the harness's DENSE-H row)")
    println("      " + hSODA.indices.map(i => s"H[$i]=${hSODA(i)}").mkString(" "))

    Vis.h1("PART B: CHECK AND COMPARISON")
    val okB = check("Sort+Align", hSA, counts) & check("SODA-Paper", hSODA, counts)
    Vis.why(s"The work on one node, for this input (n = $nTotal, k = $k):",
            "  Sort+Align: OSORT of n keys -> scan -> OCompact of n entries -> ReverseOCompact of k entries.",
            s"  SODA-Paper: OSort of n keys -> scan -> bucket ids -> OSort of n records by bucket -> positions",
            s"              -> pad to l = ${Vis.lastL} slots -> ODistribute over ${Vis.lastL} slots (${Vis.lastOdRounds} rounds, nothing moves)",
            s"              -> OMerge of one run (nothing) -> scan -> OLocalFilter: ${Vis.lastNumChunks} chunk sorts of cnt = ${Vis.lastCnt} slots.",
            "Both start with the same OSORT and scan. Sort+Align then needs two compactions (O(n log n) each); SODA needs",
            "a second full sort, ODistribute and OLocalFilter. When k = n (every key distinct), cnt = n and |D| = l is a bit",
            "larger than n, so OLocalFilter sorts ceil(l / n) = 2 chunks of n slots: two more full sorts. That is why",
            "SODA's computation is several times Sort+Align's in the ComputeOnly results.")

    val f = new File(histFile)
    if (f.getParentFile != null) f.getParentFile.mkdirs()
    val pw = new PrintWriter(f)
    pw.println("Key,Count,HomeNode")
    for (key <- 0 until k) pw.println(s"$key,${H(key)},${SODAStage1.homeOf(key, N)}")
    pw.close()
    println(C.CYAN + s"\n[Output] PART A histogram saved to $histFile" + C.RESET)
    if (!(okA && okB)) sys.exit(1)
  }
}
