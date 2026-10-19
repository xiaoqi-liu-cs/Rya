package SortAlignVsSODASparkClusters

import org.apache.spark.{HashPartitioner, SparkContext}
import org.apache.spark.rdd.{RDD, ShuffledRDD}
import org.apache.spark.serializer.JavaSerializer

import SODACommon.Phases

// =================================================================================================
// The Sort+Align arm: Rya's histogram step (RyaProtocol Step 2 / 2.5 with OHIST_METHOD=Sort+Align),
// without Rya's Step 1 (the input is laid out by InputLayout, as for SODA).
//   stage 1 (local)   every node runs SortAlign.runSortAlign on the keys of its partition P and holds
//                     its dense local histogram (k counts), as RyaProtocol's localHistRDD
//   stage 3 (global)  RyaProtocol's treeAggregate of the W local histograms (seqOp / combOp: element-wise
//                     sums) to the trusted driver, which then holds the dense global histogram H
// =================================================================================================
object SortAlignProtocol {

  // ===============================================================================================
  // Stage 1: one (node, local histogram) per node. RyaProtocol Step 2 with HistogramMethod = Sort+Align:
  // the keys are read with TimedIO (pull charged to IN), the histogram is the phase's CPU.
  // ===============================================================================================
  def localHistograms(keysRDD: RDD[Int], k: Int, metrics: HistMetrics)
                     (implicit sc: SparkContext): RDD[(Int, Array[Int])] = {
    println(s"\n[Sort+Align 1] Executing Sort+Align on ${keysRDD.getNumPartitions} partitions ...")
    keysRDD.mapPartitionsWithIndex { (wIdx, iter) =>
      val start = System.nanoTime()
      // Streaming read ONLY keys (RyaProtocol: wKeysBuilder over TimedIO.pull)
      val wKeysBuilder = scala.collection.mutable.ArrayBuilder.make[Int]()
      val iterTimed = TimedIO.pull(iter, metrics.s1InAcc, null)
      while (iterTimed.hasNext) wKeysBuilder += iterTimed.next()
      val wKeys = wKeysBuilder.result()
      wKeysBuilder.clear()

      val ph = new Phases(Array("OSORT", "SCAN", "OCOMPACT", "OALIGN"))
      ph.start()
      val localHist = SortAlign.runSortAlign(wKeys, k, ph)
      var i = 0
      while (i < 4) { metrics.stepAcc(i).add(ph.nanos(i)); i += 1 }

      val total = System.nanoTime() - start
      metrics.s1TotalAcc.add(total)
      metrics.s1TaskCpu.add(total - iterTimed.nanos)      // this node's stage-1 CPU
      Iterator((wIdx, localHist))
    }
  }

  // ===============================================================================================
  // Stage 3: RyaProtocol's
  //   localHistRDD.map(_._2).treeAggregate(new Array[Int](numUniqueKeys))(
  //     seqOp  = (acc, hist) => { for (i <- acc.indices) acc(i) += hist(i); acc },
  //     combOp = (acc1, acc2) => { for (i <- acc1.indices) acc1(i) += acc2(i); acc1 })
  // with Spark 3.2's RDD.treeAggregate (depth 2) spelled out:
  //   aggregatePartition: zero + the partition's histograms (seqOp)
  //   while (numPartitions > scale + ceil(numPartitions / scale)): one foldByKey level into
  //     numPartitions / scale partitions (scale = max(ceil(numPartitions^(1/2)), 2))
  //   fold: every partition folds from zero on its executor, the driver merges the results (combOp)
  // The only difference: the level's shuffle has its serializer fixed to Java. Spark's foldByKey of
  // (Int, Array[Int]) picks Kryo by itself, whatever spark.serializer says, and Kryo's varints would
  // make the shuffle length depend on the counts (Rya_Jobs at W >= 6); SODA's shuffles are Java too.
  // Executor work goes to gTotalAcc / gInAcc, the driver's merge to driverAcc.
  // ===============================================================================================
  def treeAggregate(localHistRDD: RDD[(Int, Array[Int])], k: Int, metrics: HistMetrics)
                   (implicit sc: SparkContext): Array[Int] = {
    val depth = 2
    // seqOp / combOp of RyaProtocol (element-wise sums into the first argument)
    def add(acc: Array[Int], h: Array[Int]): Array[Int] = { var i = 0; while (i < k) { acc(i) += h(i); i += 1 }; acc }

    // aggregatePartition: it.aggregate(zeroValue)(seqOp, combOp). The upstream Sort+Align runs in the
    // same task (pipelined), so only the sums are timed, not the pull.
    var partial: RDD[Array[Int]] = localHistRDD.map(_._2).mapPartitions { it =>
      var acc = new Array[Int](k)                          // zeroValue (each task deserialises its own)
      var t = 0L
      while (it.hasNext) {
        val h = it.next()
        val t0 = System.nanoTime()
        acc = add(acc, h)                                  // seqOp
        t += System.nanoTime() - t0
      }
      metrics.gTotalAcc.add(t)
      Iterator(acc)
    }
    var numPartitions = partial.partitions.length
    val scale = math.max(math.ceil(math.pow(numPartitions, 1.0 / depth)).toInt, 2)
    while (numPartitions > scale + math.ceil(numPartitions.toDouble / scale)) {
      numPartitions /= scale
      val curNumPartitions = numPartitions
      val keyed = partial.mapPartitionsWithIndex { (i, iter) => iter.map((i % curNumPartitions, _)) }
      // foldByKey(zeroValue, new HashPartitioner(curNumPartitions))(combOp).values
      partial = new ShuffledRDD[Int, Array[Int], Array[Int]](keyed, new HashPartitioner(curNumPartitions))
        .setSerializer(new JavaSerializer(sc.getConf))
        .mapPartitions { iter =>
          val start = System.nanoTime()
          val pulled = TimedIO.pull(iter, metrics.gInAcc, null)
          var acc = new Array[Int](k)                      // createZero()
          while (pulled.hasNext) acc = add(acc, pulled.next()._2)
          val total = System.nanoTime() - start
          metrics.gTotalAcc.add(total)
          metrics.gTaskCpu.add(total - pulled.nanos)
          Iterator(acc)
        }
    }
    // fold(copiedZeroValue)(combOp): foldPartition on the executors, mergeResult on the driver.
    // The upstream stage runs in the same task (pipelined), so only the sums are timed.
    val results = partial.mapPartitions { it =>
      var acc = new Array[Int](k)
      var t = 0L
      while (it.hasNext) {
        val h = it.next()
        val t0 = System.nanoTime()
        acc = add(acc, h)
        t += System.nanoTime() - t0
      }
      metrics.gTotalAcc.add(t)
      Iterator(acc)
    }.collect()
    val start = System.nanoTime()
    var H = new Array[Int](k)
    for (r <- results) H = add(H, r)
    metrics.driverAcc.add(System.nanoTime() - start)
    H
  }
}
