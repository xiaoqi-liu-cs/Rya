package SortAlignVsSODASparkClusters

import org.apache.spark.{HashPartitioner, SparkContext}
import org.apache.spark.rdd.{RDD, ShuffledRDD}
import org.apache.spark.serializer.JavaSerializer
import org.apache.spark.storage.StorageLevel

import SODACommon._

// =================================================================================================
// The SODA versions (README, "SODA-Paper and SODA-Code"):
//   SODA-Paper  the paper's algorithms: Alg. 3 + Alg. 1 BuildBuckets (SODAStage1.paperStage1), stage 2
//               of Sec. 4.4 + Alg. 2 OLocalFilter (SODAStage2.paperStage2)
//   SODA-Code   the released code, flare branch oblivious_soda (SODAStage1.codeStage1,
//               SODAStage2.codeStage2)
// OSort / OMerge: OSort.scala (OSORT_IMPL); ODistribute: Krastnikov et al.'s (flare obliv_place).
// =================================================================================================
object SODAVersion {
  val SODA_PAPER = "SODA-Paper"
  val SODA_CODE = "SODA-Code"

  // ---- Step slots, named by the SODA paper's algorithm lines (SODA-Code: the released function) ----
  val A3_OSORT = 0          // Alg. 3 L1     OSort(P, key)                    | obliv_agg_presort
  val A3_SCAN = 1           // Alg. 3 L2     aggregation scan                 | stage-1 scan
  val A3_BUCKET = 2         // Alg. 3 L3-8   bucket = Hash(key[|nonce]) mod N | bucket ids, cnts[b] += 1
  val A1_OSORT = 3          // Alg. 1 L3     OSort(P, (bucket, valid, key))   | sort (is_dummy, partid, key, is_valid)
  val A1_POS_PAD = 4        // Alg. 1 L4-10  locations in buckets, padding    | calc() padding, fillers
  val A1_ODISTRIBUTE = 5    // Alg. 1 L11-12 ODistribute(P, pos), chunks      | (none: the sort places the records)
  val S2_OMERGE = 6         // Sec. 4.4 stage 2: OMerge of the received buckets | SortHelper::new_with
  val S2_SCAN = 7           // Sec. 4.4 stage 2: aggregation scan             | scan with merge_combiners
  val A2_OLOCALFILTER = 8   // Alg. 2        OLocalFilter                     | obliv_local_filter
  val NUM_STEPS = 9
  val STEP_NAMES: Array[String] = Array("A3-L1", "A3-L2", "A3-L3..8", "A1-L3", "A1-L4..10", "A1-L11..12",
                                        "S2-OMERGE", "S2-SCAN", "A2")
}

object SODAProtocol {

  // ===============================================================================================
  // SODA's oblivious aggregate (COUNT) with N = numNodes output partitions.
  //
  // As in flare (ShuffleDependency.do_shuffle_task -> obliv_agg_presort + obliv_agg_stage1, and
  // Shuffled.compute -> obliv_agg_stage2): stage 1 on every input partition, the exchange, stage 2 on
  // every node. Node j ends with R_j, the counts of its home keys Hash(key) mod N: SODA's output.
  // Input: the keys of every partition P (SODA reads only the keys, as Rya's OHIST does).
  // Returns (node, R_j) per node.
  // ===============================================================================================
  def runSoda(method: String, keysRDD: RDD[Int], numNodes: Int, k: Int,
              nGlobalTotal: Int, metrics: HistMetrics)(implicit sc: SparkContext): RDD[(Int, Array[Long])] =
    stage2(method, stage1(method, keysRDD, numNodes, k, nGlobalTotal, metrics), keysRDD.getNumPartitions,
           numNodes, k, nGlobalTotal, metrics)

  // ===============================================================================================
  // Stage 1 on every sender: Alg. 3 + Alg. 1 (BuildBuckets), ending with ODistribute and the chunking
  // into N buckets. Returns the (destination j, bucket j) pairs of every sender: its local aggregate
  // (the counts of its own keys), laid out in N padded buckets for the exchange.
  // ===============================================================================================
  def stage1(method: String, keysRDD: RDD[Int], numNodes: Int, k: Int,
             nGlobalTotal: Int, metrics: HistMetrics)(implicit sc: SparkContext): RDD[(Int, Array[Long])] = {
    val N = numNodes
    val codeVersion = method == SODAVersion.SODA_CODE
    val numSenders = keysRDD.getNumPartitions         // public

    println(s"\n[SODA 1] Executing $method stage 1 (Alg. 3 + BuildBuckets) on $numSenders partitions ...")
    keysRDD.mapPartitionsWithIndex { (mIdx, iter) =>
      val start = System.nanoTime()
      // Collect the keys of P (TimedIO charges the pull to IN, as in Rya's OHIST).
      val keysBuilder = scala.collection.mutable.ArrayBuilder.make[Int]()
      val iterTimed = TimedIO.pull(iter, metrics.s1InAcc, null)
      while (iterTimed.hasNext) keysBuilder += iterTimed.next()
      val keys = keysBuilder.result()

      // Packer is not Serializable; its bit widths depend only on public values (N, k, n).
      val pk = SODAStage1.packer(N, k, nGlobalTotal)
      val ph = new Phases(SODAVersion.STEP_NAMES)
      ph.start()
      val buckets =
        if (codeVersion) SODAStage1.codeStage1(keys, N, pk, ph, 1000L + mIdx)
        else SODAStage1.paperStage1(keys, N, pk, ph)
      var i = 0
      while (i < SODAVersion.NUM_STEPS) { metrics.stepAcc(i).add(ph.nanos(i)); i += 1 }

      // Output build: one (destination, bucket) pair per destination. A bucket is shipped as one
      // Array[Long] of public length, the most compact form Spark can send.
      val tOut = System.nanoTime()
      val out = new Array[(Int, Array[Long])](N)
      var sent = 0L
      var j = 0
      while (j < N) { out(j) = (j, buckets(j)); sent += buckets(j).length; j += 1 }
      val dOut = System.nanoTime() - tOut
      metrics.s1OutAcc.add(dOut)
      metrics.exchangeRecAcc.add(sent)
      val total = System.nanoTime() - start
      metrics.s1TotalAcc.add(total)
      metrics.s1TaskCpu.add(total - iterTimed.nanos - dOut)    // this node's stage-1 CPU
      out.iterator
    }
  }

  // ===============================================================================================
  // The exchange and stage 2 on every node: OMerge + scan, Alg. 2. Returns (node j, R_j).
  // ===============================================================================================
  def stage2(method: String, bucketsRDD: RDD[(Int, Array[Long])], numSenders: Int, numNodes: Int, k: Int,
             nGlobalTotal: Int, metrics: HistMetrics)(implicit sc: SparkContext): RDD[(Int, Array[Long])] = {
    val N = numNodes
    val codeVersion = method == SODAVersion.SODA_CODE
    // ---------------- Exchange (SODA Sec. 4.2): sender i sends its bucket j to node j ----------------
    // partitionBy, with the serializer fixed to Java. For a shuffle whose key and value are primitives
    // or primitive arrays (here Int and Array[Long]) Spark otherwise picks Kryo by itself, whatever
    // spark.serializer says, and Kryo writes long[] as variable-length integers: an invalid record
    // (bit 62 set) takes 9 bytes and a valid one fewer, so the shuffle length would reveal how many
    // valid records (distinct keys) a sender has. Java serialization writes every Long as 8 bytes.
    val exchanged = new ShuffledRDD[Int, Array[Long], Array[Long]](bucketsRDD, new HashPartitioner(N))
      .setSerializer(new JavaSerializer(sc.getConf))
    // ---------------- Stage 2 on every node: OMerge + scan, Alg. 2 ----------------
    println(s"\n[SODA 2] Executing $method stage 2 (OMerge + scan + OLocalFilter) on the $N nodes ...")
    exchanged.mapPartitionsWithIndex { (j, iter) =>
      val start = System.nanoTime()
      val iterTimed = TimedIO.pull(iter, metrics.s2InAcc, null)
      val received = new Array[Array[Long]](numSenders)
      var c = 0
      while (iterTimed.hasNext) { received(c) = iterTimed.next()._2; c += 1 }
      require(c == numSenders, s"node $j received $c buckets, expected $numSenders")
      val ph = new Phases(SODAVersion.STEP_NAMES)
      ph.start()
      // Stage 2 starts with an OMerge of all received buckets, so the order in which the buckets
      // arrived does not matter.
      val R =
        if (codeVersion) SODAStage2.codeStage2(received, k, SODAStage1.packer(N, k, nGlobalTotal), ph, nGlobalTotal)
        else SODAStage2.paperStage2(received, k, ph, nGlobalTotal)
      var i = 0
      while (i < SODAVersion.NUM_STEPS) { metrics.stepAcc(i).add(ph.nanos(i)); i += 1 }
      val total = System.nanoTime() - start
      metrics.s2TotalAcc.add(total)
      metrics.s2TaskCpu.add(total - iterTimed.nanos)             // this node's stage-2 CPU
      metrics.s2EndMsAcc.add(System.currentTimeMillis())        // SODA is done on this node
      metrics.outRecAcc.add(R.length)
      if (debugSteps) {
        val names = SODAVersion.STEP_NAMES
        println(f"      [DEBUG] $method stage 2 node $j: |D| = ${received.map(_.length).sum}%,d, |R| = ${R.length}%,d, " +
                Seq(SODAVersion.S2_OMERGE, SODAVersion.S2_SCAN, SODAVersion.A2_OLOCALFILTER)
                  .map(t => f"${names(t).trim} ${ph.nanos(t) / 1e9}%.3f s").mkString(", ") +
                f", thread ${Thread.currentThread().getName}")
      }
      Iterator((j, R))
    }
  }

  // -DDEBUG_TASK_STEPS=true prints the step times of every stage-2 task (diagnostics only).
  private def debugSteps: Boolean = sys.props.getOrElse("DEBUG_TASK_STEPS", "false").trim.equalsIgnoreCase("true")

  // ===============================================================================================
  // HIST_END=global, stage 3 (NOT part of SODA, whose output is R_j at node j): the dense global
  // histogram on the trusted driver, the endpoint of Sort+Align's treeAggregate as well. Every node
  // returns its R_j to the driver (sum of |R_j| = k records), the driver OMerges them into H
  // (SODAGlobalHistogram.assemble). The driver's time goes to driverAcc.
  // ===============================================================================================
  def gatherToDriver(outRDD: RDD[(Int, Array[Long])], k: Int, metrics: HistMetrics): Array[Int] = {
    val outputs = outRDD.collect()
    val start = System.nanoTime()
    val H = SODAGlobalHistogram.assemble(outputs.map(_._2), k)
    metrics.driverAcc.add(System.nanoTime() - start)
    H
  }
}
