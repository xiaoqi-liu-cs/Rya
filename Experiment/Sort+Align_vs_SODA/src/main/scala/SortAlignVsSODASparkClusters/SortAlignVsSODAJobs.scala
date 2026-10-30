package SortAlignVsSODASparkClusters

import scala.io.Source
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.io.{File, FileWriter}

// Spark dependencies
import org.apache.spark.{SparkConf, SparkContext, HashPartitioner}
import org.apache.spark.rdd.RDD
// StorageLevel for memory optimization if memory is not enough
import org.apache.spark.storage.StorageLevel
// Spark listener to intercept task time metrics
import org.apache.spark.scheduler.{SparkListener, SparkListenerExecutorMetricsUpdate, SparkListenerStageCompleted, SparkListenerTaskEnd, StageInfo}
import org.apache.spark.executor.ExecutorMetrics
import org.apache.spark.util.{CollectionAccumulator, LongAccumulator}

import SODACommon.Phases

// =================================================================================================
// Sort+Align_vs_SODA: the histogram step alone, Rya's Sort+Align against SODA's oblivious aggregate
// (COUNT) [Li et al., PVLDB'23], in one harness (README).
//
// For every method (METHODS = Sort+Align, SODA-Paper, SODA-Code) one run is:
//   Step 0    load the CSV (as RyaJobs), lay the keys out over the W nodes BEFORE the timer
//             (InputLayout: Rya's Step 1 placement, no random distribution), so every method on every
//             node starts from the same partition P
//   timer
//   Sort+Align  local: SortAlign on every node -> a dense local histogram per node
//               global: + Rya's treeAggregate of the local histograms -> H on the trusted driver
//   SODA        local: Alg. 3 + BuildBuckets on every node (up to ODistribute)
//               global: + exchange + stage 2 (OMerge, scan, OLocalFilter): R_j on node j (SODA's own
//               end) + the driver gathers the R_j and OMerges them -> H on the trusted driver
//   timer (HIST_END = local | global)
// The SparkContext, timer boundaries, OSort (OSORT_IMPL), serializer and reporting are the same for
// every method; only the histogram algorithm differs.
// =================================================================================================

// Custom production-grade interceptor that captures physical hardware metrics safely
class HardwareListener extends SparkListener {
  var totalGCTime: Long = 0L
  // Spark Network communication overhead
  var totalShuffleReadBytes: Long = 0L
  var totalShuffleWriteBytes: Long = 0L
  // Blocking time experienced by Reducer nodes on the network due to bandwidth saturation and waiting to fetch data.
  var totalFetchWaitTime: Long = 0L
  // The time spent purely on CPU and I/O blocking by Mapper nodes to serialize data into Kryo format and write it to the disk file system.
  var totalWriteTime: Long = 0L
  // Tracks how much data Spark was forced to dump from RAM to Disk due to memory pressure
  var totalMemoryBytesSpilled: Long = 0L
  var totalDiskBytesSpilled: Long = 0L
  // Time spent serializing task results before sending them over the RPC network
  var totalResultSerializationTime: Long = 0L

  // Peak of every memory metric Spark samples on each executor, per executor. Spark polls them on the
  // executor itself every spark.executor.metrics.pollingInterval and ships the peak with each
  // heartbeat, so these are real high-water marks, not values read at a task boundary. "In use"
  // includes garbage not collected yet, so each bounds the live data from above.
  val peakMetricsByExecutor = scala.collection.mutable.HashMap.empty[String, Array[Long]]

  private def recordPeaks(execId: String, m: ExecutorMetrics): Unit = {
    if (m == null || execId == null) return
    val cur = peakMetricsByExecutor.getOrElseUpdate(execId, new Array[Long](HardwareListener.MEM_METRICS.length))
    var i = 0
    while (i < HardwareListener.MEM_METRICS.length) {
      val v = try m.getMetricValue(HardwareListener.MEM_METRICS(i)) catch { case _: Throwable => 0L }
      if (v > cur(i)) cur(i) = v
      i += 1
    }
  }

  /** Peak JVM heap in use on each executor, kept for the one-line summary. */
  def peakHeapByExecutor: scala.collection.Map[String, Long] =
    peakMetricsByExecutor.map { case (id, v) => (id, v(HardwareListener.HEAP)) }

  override def onTaskEnd(taskEnd: SparkListenerTaskEnd): Unit =
    recordPeaks(taskEnd.taskInfo.executorId, taskEnd.taskExecutorMetrics)

  // The heartbeat carries the peaks the executor polled between two heartbeats: without this the
  // report would only ever see the value a metric happened to have when a task finished.
  override def onExecutorMetricsUpdate(u: SparkListenerExecutorMetricsUpdate): Unit =
    u.executorUpdates.foreach { case (_, m) => recordPeaks(u.execId, m) }

  override def onStageCompleted(stageCompleted: SparkListenerStageCompleted): Unit = {
    val metrics = stageCompleted.stageInfo.taskMetrics
    if (metrics != null) {
      totalGCTime += metrics.jvmGCTime
      totalShuffleReadBytes += (metrics.shuffleReadMetrics.remoteBytesRead + metrics.shuffleReadMetrics.localBytesRead)
      totalShuffleWriteBytes += metrics.shuffleWriteMetrics.bytesWritten
      totalFetchWaitTime += metrics.shuffleReadMetrics.fetchWaitTime
      totalWriteTime += metrics.shuffleWriteMetrics.writeTime
      totalMemoryBytesSpilled += metrics.memoryBytesSpilled
      totalDiskBytesSpilled += metrics.diskBytesSpilled
      totalResultSerializationTime += metrics.resultSerializationTime
    }
  }
}

object HardwareListener {
  // Spark 3.x ExecutorMetrics, in the order the report prints them. Unknown names degrade to 0.
  val MEM_METRICS: Array[String] = Array(
    "JVMHeapMemory",           // 0  whole heap in use
    "OnHeapStorageMemory",     // 1  Spark's storage pool, inside the heap
    "OnHeapExecutionMemory",   // 2  Spark's execution pool, inside the heap
    "OnHeapUnifiedMemory",     // 3  = storage + execution
    "JVMOffHeapMemory",        // 4  metaspace + code cache + compressed class space
    "DirectPoolMemory",        // 5  NIO / Netty direct buffers
    "MappedPoolMemory",        // 6  mmap'd files
    "MinorGCCount", "MinorGCTime", "MajorGCCount", "MajorGCTime",   // 7 8 9 10
    "ProcessTreeJVMRSSMemory"  // 11 only with spark.executor.processTreeMetrics.enabled
  )
  val HEAP = 0; val STORAGE = 1; val EXECUTION = 2; val UNIFIED = 3
  val OFFHEAP = 4; val DIRECT = 5; val MAPPED = 6
  val MINOR_GC_N = 7; val MINOR_GC_MS = 8; val MAJOR_GC_N = 9; val MAJOR_GC_MS = 10
  val RSS = 11
}

// Bytes of the task results sent to the driver (collect / fold), which the shuffle counters of
// HardwareListener do not see: Sort+Align's treeAggregate and SODA's gather end with them.
class ResultSizeListener extends SparkListener {
  var totalResultBytes: Long = 0L
  override def onTaskEnd(taskEnd: SparkListenerTaskEnd): Unit = {
    val m = taskEnd.taskMetrics
    if (m != null) totalResultBytes += m.resultSize
  }
}

// Time accumulators of one run. Every stage is TOTAL / IN / OUT, CPU = TOTAL - IN - OUT (Rya_Jobs).
class HistMetrics()(implicit sc: SparkContext) extends Serializable {
  // Stage 1: local, on every node (Sort+Align; SODA's Alg. 3 + BuildBuckets)
  val s1TotalAcc: LongAccumulator = sc.longAccumulator("Hist_S1_Total")
  val s1InAcc: LongAccumulator = sc.longAccumulator("Hist_S1_In")
  val s1OutAcc: LongAccumulator = sc.longAccumulator("Hist_S1_Out")
  // Stage 2: SODA's stage 2, on every node after the exchange
  val s2TotalAcc: LongAccumulator = sc.longAccumulator("Hist_S2_Total")
  val s2InAcc: LongAccumulator = sc.longAccumulator("Hist_S2_In")
  val s2OutAcc: LongAccumulator = sc.longAccumulator("Hist_S2_Out")
  // Stage 3: the global combine, its tasks (Sort+Align's treeAggregate) and the trusted driver's part
  val gTotalAcc: LongAccumulator = sc.longAccumulator("Hist_G_Total")
  val gInAcc: LongAccumulator = sc.longAccumulator("Hist_G_In")
  val gOutAcc: LongAccumulator = sc.longAccumulator("Hist_G_Out")
  val driverAcc: LongAccumulator = sc.longAccumulator("Hist_Driver")
  // CPU of every node per stage, for the slowest node
  val s1TaskCpu: CollectionAccumulator[java.lang.Long] = sc.collectionAccumulator[java.lang.Long]("Hist_S1_TaskCpu")
  val s2TaskCpu: CollectionAccumulator[java.lang.Long] = sc.collectionAccumulator[java.lang.Long]("Hist_S2_TaskCpu")
  val gTaskCpu: CollectionAccumulator[java.lang.Long] = sc.collectionAccumulator[java.lang.Long]("Hist_G_TaskCpu")
  // SODA: records in the buckets (sum of the bucket lengths of all senders), and sum of |R_j|
  val exchangeRecAcc: LongAccumulator = sc.longAccumulator("SODA_Exchange_Records")
  val outRecAcc: LongAccumulator = sc.longAccumulator("SODA_Output_Records")
  // SODA: wall-clock instant (ms) at which each node finished stage 2; the latest one is SODA's own end
  val s2EndMsAcc: CollectionAccumulator[java.lang.Long] = sc.collectionAccumulator[java.lang.Long]("SODA_S2_End_Ms")
  // Per-step CPU, indexed by the step slots (Methods.SA_* or SODAVersion.*). Built in the companion: a
  // lambda in this class body that used `sc` would turn `sc` into a field, and the task closures that
  // capture this object would then try to serialize the SparkContext.
  val stepAcc: Array[LongAccumulator] = HistMetrics.stepAccumulators(sc)
}

object HistMetrics {
  def stepAccumulators(sc: SparkContext): Array[LongAccumulator] =
    Array.tabulate(Methods.NUM_STEPS)(i => sc.longAccumulator(s"Hist_Step_$i"))
}

object SortAlignVsSODAJobs {

  // ===============================================================================================
  // Explicit GC enforcer to reset memory state between heavy experiments
  // ===============================================================================================
  def forceGcAndCooldown(waitTimeMs: Long = 1000): Unit = {
    val runtime = Runtime.getRuntime
    val usedMemoryBefore = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024 * 1024)
    println(s"          [JVM] Allow ${waitTimeMs/1000}s to release memory.")
    // Double-GC phase before sleep to reclaim C++ DirectByteBuffers
    System.gc()
    // Force JVM to execute finalizers.
    // Netty's DirectByteBuffers (Off-Heap Memory used for Spark Shuffle) rely on Finalizers.
    // Without this, off-heap memory leaks across loops and causes silent Shuffle Deadlocks!
    System.runFinalization()
    System.gc()
    System.runFinalization()
    Thread.sleep(waitTimeMs)
    val usedMemoryAfter = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024 * 1024)
    println(s"          [JVM] GC: ${usedMemoryBefore}GB -> ${usedMemoryAfter}GB.")
  }

  // ===============================================================================================
  // Where the executor's memory went
  //
  // Two independent sources, because neither sees the whole picture:
  //   EnclaveMemoryProbe       - one consistent sample per executor, taken when its heap was fullest, from
  //                              the JVM's MXBeans and from /proc. Inside Gramine /proc is the
  //                              enclave's own, so this is the only way to see what is NOT Java heap.
  //   Spark's ExecutorMetrics  - the only place the two Spark memory pools (storage / execution, both
  //                              INSIDE the heap) can be read from; each is that metric's own peak.
  // The first block adds up exactly to its first line; the second block lists peaks that need not
  // have happened at the same moment and are therefore not subtracted from each other.
  // ===============================================================================================
  def printMemoryBreakdown(hw: HardwareListener, numWorkers: Int)(implicit sc: SparkContext): Unit = {
    if (!EnclaveMemoryProbe.enabled) return   // -DMEMORY_MONITOR=true
    val G = 1024.0 * 1024.0 * 1024.0
    val P = EnclaveMemoryProbe
    // Spark reports the driver as an executor too; in local mode it is the only one.
    val metrics = hw.peakMetricsByExecutor.filter { case (id, _) => sc.isLocal || id != "driver" }.values.toArray
    if (metrics.isEmpty) return

    // One task per executor picks up that executor's samples (single-core executors, so numWorkers
    // tasks land one per executor); an executor that died leaves its row out.
    val probes: Array[Array[Long]] =
      // The closure names the object itself: capturing the local alias P would ship the object
      // module, which is not Serializable.
      try if (sc.isLocal) Array(EnclaveMemoryProbe.snapshot())
          else sc.parallelize(0 until numWorkers, numWorkers)
                 .mapPartitions(_ => Iterator((org.apache.spark.SparkEnv.get.executorId, EnclaveMemoryProbe.snapshot())))
                 .collect().groupBy(_._1).values.map(_.head._2).toArray   // one row per executor
      catch { case t: Throwable => println(s"      [mem] memory probe unavailable: $t"); Array.empty }

    def fmt(vs: Array[Long]): String =
      if (vs.isEmpty) "        n/a"
      else f"${vs.min / G}%6.2f /${vs.sum.toDouble / vs.length / G}%6.2f /${vs.max / G}%6.2f"
    // Values the executor could read (-1 = not available there).
    def col(i: Int) = fmt(metrics.map(_(i)).filter(_ >= 0))
    def at(v: Array[Long], i: Int) = v(P.NVALUES + i)
    // A quantity of the consistent sample; only executors that could read every input take part.
    def sample(needs: Int*)(f: Array[Long] => Long) =
      fmt(probes.filter(v => needs.forall(at(v, _) >= 0)).map(f))
    def row(label: String, value: String, note: String = "") = println(f"        $label%-44s $value%s$note%s")

    val sgx = new File("/dev/attestation").exists   // gramine-direct and gramine-sgx both have it
    val hasRss = probes.exists(at(_, P.RSS) >= 0)
    val threads = if (probes.isEmpty) 0L else probes.map(at(_, P.THREADS)).max

    // Short jobs leave executors without task metrics; the probe reaches every executor.
    println(f"[5] MEMORY BREAKDOWN per executor (GB: min / mean / max over ${math.max(probes.length, metrics.length)}%d executors)")
    if (probes.nonEmpty) {
      val encl = probes.map(at(_, P.TOTAL)).filter(_ > 0)
      if (sgx && encl.nonEmpty) {
        // edmm_enable = false: Gramine maps the whole enclave at start-up, and its /proc/meminfo
        // reports the address space it has handed out, not the pages actually touched. Almost all of
        // it is reserved by the JVM before the first record is allocated, which is why a larger -Xmx
        // needs a larger enclave.
        val used = probes.map(at(_, P.USED)).filter(_ >= 0)
        println(f"      when its heap was fullest, the ${encl.max / G}%.0f GB enclave had handed out " +
                f"${fmt(used)}%s   -> ${(encl.max - (if (used.isEmpty) 0L else used.max)) / G}%.2f GB still free")
        row("JVM heap in use", sample()(at(_, P.HEAP)))
        row("JVM heap committed, not in use", sample()(v => at(v, P.HEAP_C) - at(v, P.HEAP)))
        row("JVM heap reserved (-Xmx), not committed", sample()(v => at(v, P.HEAP_MAX) - at(v, P.HEAP_C)))
        row("JVM non-heap committed (metaspace/code/class)", sample()(at(_, P.NONHEAP_C)))
        row("Netty / NIO direct buffers", sample()(at(_, P.DIRECT)))
        row("reserved by -XX flags, not in use", sample()(v => at(v, P.NATIVE_RES) - at(v, P.NONHEAP_C) - at(v, P.DIRECT)),
            "   (MaxMetaspace + CompressedClassSpace + ReservedCodeCache + MaxDirectMemory)")
        row("Gramine LibOS, thread stacks, JVM native", sample(P.USED)(v => at(v, P.USED) - at(v, P.HEAP_MAX) - at(v, P.NATIVE_RES)),
            f"   (the rest; $threads%d threads)")
      } else if (hasRss) {
        println(f"      when its heap was fullest, the process was (VmRSS)  ${sample(P.RSS)(at(_, P.RSS))}%s")
        // Natively a committed page is only resident once touched, and G1 commits far ahead of use,
        // so "committed" cannot be subtracted from VmRSS. The split is by what is known to be resident.
        row("JVM heap in use", sample(P.RSS)(at(_, P.HEAP)))
        row("JVM non-heap committed (metaspace/code/class)", sample(P.RSS)(at(_, P.NONHEAP_C)))
        row("Netty / NIO direct buffers", sample(P.RSS)(at(_, P.DIRECT)))
        row("freed heap pages, stacks, GC, JIT", sample(P.RSS)(v => at(v, P.RSS) - at(v, P.HEAP) - at(v, P.NONHEAP_C) - at(v, P.DIRECT)),
            f"   (the rest; $threads%d threads; G1 had committed ${fmt(probes.filter(at(_, P.RSS) >= 0).map(at(_, P.HEAP_C))).trim}%s)")
      }
    }
    println("      peak of each over the whole run (need not coincide):")
    row("JVM heap in use", col(HardwareListener.HEAP))
    row("  Spark storage pool (cached RDD blocks)", col(HardwareListener.STORAGE))
    row("  Spark execution pool (shuffle / sort)", col(HardwareListener.EXECUTION))
    row("  the algorithm's own objects", fmt(metrics.map(v => v(HardwareListener.HEAP) - v(HardwareListener.UNIFIED))))
    row("mmap'd files", col(HardwareListener.MAPPED))
    if (hasRss) row("process resident (VmRSS)", fmt(probes.map(_(P.RSS)).filter(_ >= 0)))
    if (!sgx) {
      val node = probes.map(_(P.USED)).filter(_ >= 0)
      val total = probes.map(_(P.TOTAL)).filter(_ > 0)
      if (node.nonEmpty && total.nonEmpty)
        println(f"      node: ${node.max / G}%.2f of ${total.max / G}%.0f GB of RAM in use at the peak (every executor on it plus the page cache)")
    }
    val gc = metrics.map(v => (v(HardwareListener.MINOR_GC_N), v(HardwareListener.MINOR_GC_MS),
                               v(HardwareListener.MAJOR_GC_N), v(HardwareListener.MAJOR_GC_MS)))
    if (gc.exists(_._1 > 0))
      println(f"      GC on the busiest executor: minor ${gc.map(_._1).max}%d x ${gc.map(_._2).max / 1000.0}%.1f s," +
              f" major ${gc.map(_._3).max}%d x ${gc.map(_._4).max / 1000.0}%.1f s")
  }

  // ===============================================================================================
  // Warm up every method's local code path to trigger full JIT compilation (RyaJobs.runJITWarmup warms
  // its histogram on 16384 keys, twice). Two key ranges, so that both branches of SODA's released local
  // filter (len <= |D|/2 and len > |D|/2) are compiled. Uses the OSORT_IMPL of this run.
  // ===============================================================================================
  def runJITWarmup(methods: Seq[String], numNodes: Int): Unit = {
    println(Console.YELLOW + s"\n=== Starting JIT Compiler Warmup (${methods.mkString(", ")}) ===" + Console.RESET)
    val warmupSize = 16384
    val N = numNodes
    for (_ <- 1 to 2; kWarm <- Seq(512, warmupSize); method <- methods) {
      // Every key of [0, kWarm) occurs (k = the number of distinct keys, as in the experiments); the
      // remaining keys are uniform; then a Fisher-Yates shuffle. Fixed seed.
      val rand = new scala.util.Random(42)
      val warmupKeys = Array.tabulate(warmupSize)(i => if (i < kWarm) i else rand.nextInt(kWarm))
      for (i <- warmupSize - 1 to 1 by -1) {
        val j = rand.nextInt(i + 1)
        val t = warmupKeys(i); warmupKeys(i) = warmupKeys(j); warmupKeys(j) = t
      }
      val parts = Array.tabulate(N)(w => warmupKeys.indices.filter(_ % N == w).map(warmupKeys).toArray)
      if (method == Methods.SORT_ALIGN) {
        parts.foreach { p =>
          val ph = new Phases(Array("OSORT", "SCAN", "OCOMPACT", "OALIGN"))
          ph.start()
          SortAlign.runSortAlign(p, kWarm, ph)
        }
      } else {
        val pk = SODAStage1.packer(N, kWarm, warmupSize)
        val buckets = parts.zipWithIndex.map { case (p, w) =>
          val ph = new Phases(SODAVersion.STEP_NAMES)
          ph.start()
          if (method == Methods.SODA_CODE) SODAStage1.codeStage1(p, N, pk, ph, 1000L + w)
          else SODAStage1.paperStage1(p, N, pk, ph)
        }
        val outputs = Array.tabulate(N) { j =>
          val ph = new Phases(SODAVersion.STEP_NAMES)
          ph.start()
          val received = buckets.map(b => b(j))
          if (method == Methods.SODA_CODE) SODAStage2.codeStage2(received, kWarm, pk, ph, warmupSize)
          else SODAStage2.paperStage2(received, kWarm, ph, warmupSize)
        }
        SODAGlobalHistogram.assemble(outputs, kWarm)
      }
    }
    forceGcAndCooldown()
    println(Console.YELLOW + "=== JIT Warmup Complete ===" + Console.RESET)
  }

  // ===============================================================================================
  // SparkContext Initializer based on Job Type
  // ===============================================================================================
  def initSparkContext(numWorkers: Int): SparkContext = {
    // For Spark Init
    val tmpJobType = sys.props.getOrElse("CURRENT_JOB", "").toLowerCase
    val tmpSparkCores = sys.props.getOrElse("SPARK_CORES", "4")

    // [Spark: Initialize Spark Context]
    // SPARK_COMPRESSION: "false" (the default here) disables every Spark payload compressor.
    // See the block in the SparkConf below for why an oblivious protocol cannot leave them on.
    val sparkCompression: String = {
      val v = sys.props.getOrElse("SPARK_COMPRESSION", "false")
      if (v == null || v.trim.isEmpty) "false" else v.trim.toLowerCase
    }
    val sparkConf = new SparkConf()
      .setAppName(s"SortAlignVsSODA-$tmpJobType-Workers-$numWorkers")
      .setMaster(s"local[$tmpSparkCores]")
      // Critical Spark Reliability Configurations for massive loops
      .set("spark.ui.enabled", "false") // Prevent Spark Web UI from leaking massive DAG history in memory
      .set("spark.network.timeout", "1200s") // Prevent Netty Shuffle Fetch Deadlocks during heavy GC
      .set("spark.executor.heartbeatInterval", "100s") // Prevent executor silent drops
      // Sample the JVM memory metrics every second instead of only on the heartbeat, so that
      // [5] MEMORY BREAKDOWN reports a real peak and not a value from a quiet moment.
      .set("spark.executor.metrics.pollingInterval", "1s")
      // Disable High-performance Kryo serialization (Cause it will slowdown our performance a lot in our case).
      .set("spark.serializer", "org.apache.spark.serializer.JavaSerializer")
      // spark.kryoserializer.buffer.max and maxResultSize to prevent Buffer Overflow on huge datasets
      .set("spark.kryoserializer.buffer.max", "2047m")
      .set("spark.driver.maxResultSize", "0")
      // 1. Network & RPC Encryption
      // Simulates the overhead of encryption in a distributed environment.
      .set("spark.network.crypto.enabled", "true")
      .set("spark.authenticate", "true") // Default is SASL, switch to more modern AES RPC encryption
      // 2. Disk I/O Encryption (Local Disk / Spill Encryption)
      // Ensures that when RDDs spill to disk (e.g., MEMORY_AND_DISK_SER), data written to the host file system is AES-encrypted.
      .set("spark.io.encryption.enabled", "true")
      .set("spark.io.encryption.keySizeBits", "128") // 128-bit AES
      // 3. Payload compression (spark.shuffle.compress, spark.shuffle.spill.compress, spark.broadcast.compress and spark.rdd.compress) -- DISABLED.
      // Spark compresses a block BEFORE encrypting it, so the ciphertext LENGTH  is not oblivious and depends on key distribution.
      // We therefore keep compression OFF.
      .set("spark.shuffle.compress", sparkCompression)
      .set("spark.shuffle.spill.compress", sparkCompression)
      .set("spark.broadcast.compress", sparkCompression)
      .set("spark.rdd.compress", sparkCompression)
      // Speculation relaunches a task that is running slowly, the duplicate REFETCHES the same shuffle partition.
      // Dynamic allocation adds and removes executors according to the pending task queue, so the traffic matrix changes between runs and
      // repeated measurements stop being comparable. A site-wide spark-defaults.conf on a real cluster often overrides them.
      .set("spark.speculation", "false")
      .set("spark.dynamicAllocation.enabled", "false")


    // Apply strict Direct RPC parameters ONLY for ITERATIVE algorithms (PAGERANK) to
    // avoid PalStreamOpen failed and EAGAIN error in SGX!! (Increase the size if you meet EAGAIN error again).
    // Single-pass jobs (GlobalSort, Median, InvertedIndex) use default BlockManager to prevent SGX OOM.
    // NOTICE: This will slower the overall time by 5%, and increase the memory we need, but PageRank can't work in SGX without this 2 configs.
    if (tmpJobType == "pagerank") {
      println(Console.YELLOW + "[Spark Config] Iterative Job detected. Enabling Max Direct Result Size to bypass BlockManager!" + Console.RESET)
      // Force Spark to return results DIRECTLY via RPC, bypassing BlockManager streams.
      // Spark default BlockManager will incur a lot of threads, easy to get EAGAIN error.
      sparkConf.set("spark.task.maxDirectResultSize", "1073741824") // Set to 1024 MB. Default is only 1MB.
      // Increase the max RPC message size to allow these larger direct payloads to pass.
      sparkConf.set("spark.rpc.message.maxSize", "1024")            // Set to 1024 MB. Default is 128 MB.
    } else {
      println(Console.YELLOW + "[Spark Config] Single-pass Job detected. Using default BlockManager streaming." + Console.RESET)
    }

    // Make SparkContext implicit for metrics
    // Memory configuration, OFF by default (MANUALLY_SET_SPARK_MEMORY=false -> Spark's own 0.6 / 0.5).
    // Turn it on only when a run dies with OutOfMemoryError.
    val manualSparkMemory = sys.props.getOrElse("MANUALLY_SET_SPARK_MEMORY", "false").trim.toLowerCase == "true"
    if (manualSparkMemory) {
      sparkConf.set("spark.memory.fraction", sys.props.getOrElse("SPARK_MEMORY_FRACTION", "0.1"))
      sparkConf.set("spark.memory.storageFraction", sys.props.getOrElse("SPARK_MEMORY_STORAGE_FRACTION", "0.5"))
    }

    println(Console.YELLOW + s"[Spark Config] MANUALLY_SET_SPARK_MEMORY=$manualSparkMemory " +
            s"memory.fraction=${sparkConf.get("spark.memory.fraction", "Spark default 0.6")} " +
            s"storageFraction=${sparkConf.get("spark.memory.storageFraction", "Spark default 0.5")} " +
            s"maxHeap=${Runtime.getRuntime.maxMemory() / (1024 * 1024)}MB" + Console.RESET)

    ClusterSetup.configure(sparkConf, numWorkers)   // [CLUSTER]
    implicit val sc: SparkContext = new SparkContext(sparkConf)
    // Only print warning from Spark
    sc.setLogLevel("WARN")
    ClusterSetup.prepareExecutors(sc, numWorkers)   // [CLUSTER]

    // return sparkContext
    sc
  }


  // ===============================================================================================
  // One repetition: fresh SparkContext, Step 0, the histogram of `method`, checks, report, teardown.
  // ===============================================================================================
  def runOnce(method: String, currentInputFile: String, currentKeyColumn: String, numWorkers: Int,
              repStr: String, sleepingTime: Long): (RunResult, CompareConfig) = {
    val currentFileName = new java.io.File(currentInputFile).getName

    // ===============================================================================================
    // Step 0: Spark Initial & Load Initial Data (as RyaJobs)
    // ===============================================================================================
    implicit val sc: SparkContext = initSparkContext(numWorkers)
    // Local mode: the executor is this JVM, so its memory probe starts here (-DMEMORY_MONITOR=true)
    EnclaveMemoryProbe.start()

    println(s"\n\n[Step 0] Distributed Loading Records from $currentFileName for Current Method: $method & Current Workers: $numWorkers ...\n")
    val rawTextRDD = sc.textFile(currentInputFile)
    val headerLine = rawTextRDD.first()
    val originalHeader = headerLine.split(",").map(_.trim)
    val keyColIdx = originalHeader.indexOf(currentKeyColumn)

    var recordsRDD = rawTextRDD.filter(line => line != headerLine).map { line =>
        val cols = line.split(",").map(_.trim)
        val key = cols(keyColIdx).toInt
        (key, cols)
    }.persist(StorageLevel.MEMORY_AND_DISK_SER)

    val nGlobalTotal = recordsRDD.count().toInt
    // k = number of distinct keys, computed exactly as RyaJobs computes numUniqueKeys
    val numUniqueKeys = recordsRDD.map(_._1).distinct().count().toInt
    // Both methods hold keys in [0, k) (Rya's OHIST convention, Step0_Client_Data_Process). Public metadata.
    val maxKey = recordsRDD.map(_._1).max()
    require(maxKey < numUniqueKeys, s"keys must be in [0, $numUniqueKeys), found key $maxKey")
    val k = numUniqueKeys

    val config = CompareConfig.load(numUniqueKeys, isPrint = true)
    val local = config.histEnd == "local"

    // Client-side input keys for the checks (driver only, never inside the protocol)
    var inKeys: Array[Int] = null
    if (config.checkCorrectness) inKeys = recordsRDD.map(_._1).collect()

    // ===============================================================================================
    // Step 0.5 (NOT timed): the input partitions, the same for every method (InputLayout)
    // ===============================================================================================
    println(s"\n[Step 0.5] Laying out the keys over the $numWorkers nodes before the timer (Rya's Step 1 placement) ...")
    var keysRDD = InputLayout.layoutKeys(recordsRDD.map(_._1), numWorkers)
    keysRDD.count()
    recordsRDD.unpersist(blocking = true)
    recordsRDD = null
    forceGcAndCooldown(4000)

    // Accumulators and listeners start here, so they see the timed run only.
    val metrics = new HistMetrics()
    val hwListener = new HardwareListener()
    sc.addSparkListener(hwListener)
    val resultListener = new ResultSizeListener()
    sc.addSparkListener(resultListener)

    // <<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<
    // <<<<< THE MASTER CLOCK STARTS >>>>>
    val startTotalTime = System.nanoTime()
    val startTotalMs = System.currentTimeMillis()   // the same instant, for SODA's own end (task clocks)

    // ===============================================================================================
    // Step 1: the histogram. Outputs are persisted only for the checks, the same rule for every method
    // (they are read again only by the checks).
    // ===============================================================================================
    var localHistRDD: RDD[(Int, Array[Int])] = null      // Sort+Align, stage 1
    var bucketsRDD: RDD[(Int, Array[Long])] = null       // SODA, stage 1
    var sodaOutputRDD: RDD[(Int, Array[Long])] = null    // SODA, stage 2 (R_j)
    var globalHistogram: Array[Int] = null
    val numSenders = keysRDD.getNumPartitions
    println(s"\n[Step 1] Histogram: $method, HIST_END=${config.histEnd}, OSORT_IMPL=${config.osortImpl} ...")
    if (method == Methods.SORT_ALIGN) {
      localHistRDD = SortAlignProtocol.localHistograms(keysRDD, k, metrics)
      if (local) {
        if (config.checkCorrectness) localHistRDD.persist(StorageLevel.MEMORY_AND_DISK_SER)
        localHistRDD.count()
      } else {
        println(s"\n[Sort+Align 3] treeAggregate of the $numWorkers local histograms to the driver ...")
        globalHistogram = SortAlignProtocol.treeAggregate(localHistRDD, k, metrics)
      }
    } else {
      bucketsRDD = SODAProtocol.stage1(method, keysRDD, numWorkers, k, nGlobalTotal, metrics)
      if (local) {
        if (config.checkCorrectness) bucketsRDD.persist(StorageLevel.MEMORY_AND_DISK_SER)
        bucketsRDD.count()
      } else {
        sodaOutputRDD = SODAProtocol.stage2(method, bucketsRDD, numSenders, numWorkers, k, nGlobalTotal, metrics)
        if (config.checkCorrectness) sodaOutputRDD.persist(StorageLevel.MEMORY_AND_DISK_SER)
        println(s"\n[SODA 3] The driver gathers every R_j and OMerges them into the global histogram ...")
        globalHistogram = SODAProtocol.gatherToDriver(sodaOutputRDD, k, metrics)
      }
    }

    // <<<<< THE MASTER CLOCK STOPS >>>>>
    val totalWallClock = System.nanoTime() - startTotalTime
    // >>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>
    // SODA's own end: the last node to finish stage 2 (task clocks, same JVM in local mode).
    val s2Ends = metrics.s2EndMsAcc.value
    val nativeSec =
      if (s2Ends.isEmpty) 0.0
      else (java.util.Collections.max(s2Ends).longValue - startTotalMs) / 1000.0
    // Let the asynchronous listeners receive the last stage metrics (as RyaJobs).
    Thread.sleep(2000)

    // ===============================================================================================
    // Step 2: Performance metrics, read before the checks
    // ===============================================================================================
    val w = numWorkers.toDouble
    val st: IndexedSeq[Long] = (0 until Methods.NUM_STEPS).map(i => metrics.stepAcc(i).value.longValue)
    def lv(a: LongAccumulator): Long = a.value.longValue
    // (total, in, out) of stages 1 and 2; stage 3 = its tasks + the driver (added W times, so that the
    // per-node mean of the row is the driver's time, as RyaJobs charges its driver-side job).
    val stageTio = Map(
      1 -> (lv(metrics.s1TotalAcc), lv(metrics.s1InAcc), lv(metrics.s1OutAcc)),
      2 -> (lv(metrics.s2TotalAcc), lv(metrics.s2InAcc), lv(metrics.s2OutAcc)),
      3 -> (lv(metrics.gTotalAcc) + lv(metrics.driverAcc) * numWorkers, lv(metrics.gInAcc), lv(metrics.gOutAcc)))
    val rows = Methods.rows(method)
    // Within a stage: the shuffle-in and the glue (reading the keys into an array) go to the first row,
    // the build-out to the last row, so the rows of a stage add up to the stage.
    val phases = rows.map { row =>
      val stageRows = rows.filter(_.stage == row.stage)
      val (sT, sI, sO) = stageTio(row.stage)
      val first = row == stageRows.head
      val last = row == stageRows.last
      val stepNanos = if (row.steps.isEmpty) sT - sI - sO else row.steps.map(st).sum
      val glue = if (first && row.steps.nonEmpty) sT - sI - sO - stageRows.flatMap(_.steps).map(st).sum else 0L
      PhaseTime(row.name, (if (first) sI else 0L) / w / 1e9, (stepNanos + glue) / w / 1e9, (if (last) sO else 0L) / w / 1e9)
    }
    def maxOf(c: CollectionAccumulator[java.lang.Long]): Double =
      if (c.value.isEmpty) 0.0 else java.util.Collections.max(c.value).longValue / 1e9
    val hw = HwTimes(hwListener.totalGCTime / 1000.0,
                     hwListener.totalShuffleReadBytes / 1024.0 / 1024.0,
                     hwListener.totalShuffleWriteBytes / 1024.0 / 1024.0,
                     hwListener.totalFetchWaitTime / 1000.0,
                     hwListener.totalWriteTime / 1e9,
                     hwListener.totalMemoryBytesSpilled / 1024.0 / 1024.0,
                     hwListener.totalDiskBytesSpilled / 1024.0 / 1024.0,
                     hwListener.totalResultSerializationTime / 1000.0,
                     resultListener.totalResultBytes / 1024.0 / 1024.0)
    val result = RunResult(method, config.histEnd, config.osortImpl, numWorkers, numSenders, k, nGlobalTotal,
                           phases, rows.map(_.stage),
                           Seq(maxOf(metrics.s1TaskCpu), maxOf(metrics.s2TaskCpu), maxOf(metrics.gTaskCpu)),
                           lv(metrics.driverAcc) / 1e9, nativeSec, totalWallClock / 1e9,
                           lv(metrics.exchangeRecAcc), lv(metrics.outRecAcc), hw)

    // ===============================================================================================
    // Step 3: CheckCorrectness (client-side, after the timer; the outputs are read from the caches)
    // ===============================================================================================
    if (config.checkCorrectness && inKeys != null) {
      val t0 = System.nanoTime()
      var ok = true   // every check runs; a failure stops the run below (no CSV row for a wrong result)
      if (method == Methods.SORT_ALIGN && local) {
        println(s"\n[Check Correctness] Sort+Align local histograms ...")
        val localHists = localHistRDD.collect()
        ok &= SortAlignCheckCorrectness.checkLocal(localHists, inKeys, k)
        ok &= SortAlignCheckCorrectness.checkLocalPerNode(localHists, inKeys, k, numWorkers)
      } else if (local) {
        println(s"\n[Check Correctness] SODA stage 1 ($method): every sender's buckets after ODistribute ...")
        val tagged = bucketsRDD.mapPartitionsWithIndex { (s, it) => it.map { case (j, b) => (s, j, b) } }.collect()
        val decode: Long => Long =
          if (method == Methods.SODA_CODE) { val pk = SODAStage1.packer(numWorkers, k, nGlobalTotal); x => pk.pkvRec(x) }
          else x => x
        ok &= SODACheckCorrectness.checkStage1(tagged, decode, inKeys, k, numWorkers)
        ok &= SODACheckCorrectness.checkStage1PerSender(tagged, decode, inKeys, k, numWorkers)
      } else {
        if (method != Methods.SORT_ALIGN) {
          println(s"\n[Check Correctness 1] SODA's own output ($method): every key at its home node ...")
          ok &= SODACheckCorrectness.checkSODAOutput(sodaOutputRDD.collect(), inKeys, k, numWorkers)
        }
        println(s"\n[Check Correctness 2] The global histogram on the driver ...")
        ok &= SODACheckCorrectness.checkGlobal(inKeys, globalHistogram)
      }
      println(f"      Finish in ${(System.nanoTime() - t0) / 1e9}%.4f s.")
      inKeys = null
      val what = s"$method, HIST_END=${config.histEnd}, W=$numWorkers, $currentFileName, repetition $repStr"
      if (ok) println(Console.GREEN + s"      [CheckCorrectness] PASSED: $what" + Console.RESET)
      else {
        println(Console.RED + s"      [CheckCorrectness] FAILED: $what" + Console.RESET)
        sc.stop()
        throw new IllegalStateException(s"CheckCorrectness FAILED: $what")
      }
    }

    // ===============================================================================================
    // Step 4: Print and save
    // ===============================================================================================
    PrintResult.printMetrics(repStr, result)
    printMemoryBreakdown(hwListener, numWorkers)
    SaveResult.saveMetricsCsv(config, currentFileName, repStr, result)

    // Teardown, as RyaJobs
    println("  [Teardown] Stopping Spark Context for current Repetition...")
    localHistRDD = null
    bucketsRDD = null
    sodaOutputRDD = null
    keysRDD = null
    globalHistogram = null
    sc.stop()
    Thread.currentThread().setContextClassLoader(ClassLoader.getSystemClassLoader)
    ClusterSetup.restoreAppClassLoader()   // [CLUSTER]
    forceGcAndCooldown(sleepingTime)
    (result, config)
  }

  // ===============================================================================================
  // Main loop: InputFiles(Methods(NumWorkers(Repetitions)))
  // ===============================================================================================
  def main(args: Array[String]): Unit = {
    val dateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    println(Console.GREEN + s"\n>>> SORT+ALIGN-VS-SODA Started at: ${LocalDateTime.now().format(dateFormatter)}" + Console.RESET)
    println("=========================================================================")
    ClusterSetup.rememberAppClassLoader()   // [CLUSTER]

    val inputDir = sys.props.getOrElse("INPUT_DIRECTORY", "")
    val inputFilesList = sys.props.getOrElse("INPUT_FILES", "Weaver_0.csv").split(",")
      .map(f => new java.io.File(inputDir, f.trim).getAbsolutePath)
    val keyColumnsList = sys.props.getOrElse("KEY_COLUMN_NAMES", "column0").split(",").map(_.trim)
    require(inputFilesList.length == keyColumnsList.length, "INPUT_FILES and KEY_COLUMN_NAMES differ in length")
    val methodsList = CompareConfig.prop("METHODS", Methods.ALL.mkString(",")).split(",")
      .map(_.trim).filter(_.nonEmpty).map(Methods.parse)
    val numWorkersList = sys.props.getOrElse("NUM_WORKERS", "4").split(",").map(_.trim.toInt)
    val repetitions = sys.props.getOrElse("REPETITIONS", "1").toInt
    val sleepingTime = sys.props.getOrElse("SLEEPING_TIME", "3000").toLong

    // The FIRST repetition is a warm-up when there are at least two (as in Rya_Jobs).
    val warmupReps = if (repetitions >= 2) 1 else 0
    val measuredReps = repetitions - warmupReps
    if (warmupReps > 0)
      println(Console.YELLOW + s">>> Repetition 1 of $repetitions is a WARM-UP: it is printed and saved " +
              s"as '1(warmup)' but excluded from the median, which is taken over the remaining $measuredReps run(s)." + Console.RESET)

    // JVM Warmup, NumNodes = 4 (as RyaJobs: NumWeaver = NumReducer = 4)
    runJITWarmup(methodsList, 4)

    for (fileIdx <- inputFilesList.indices) {
      val currentInputFile = inputFilesList(fileIdx)
      val currentFileName = new java.io.File(currentInputFile).getName
      val currentKeyColumn = keyColumnsList(fileIdx)
      sys.props.put("CURRENT_INPUT_FILE", currentInputFile)
      sys.props.put("CURRENT_KEY_COLUMN_NAME", currentKeyColumn)

      for (method <- methodsList) {
        sys.props.put("CURRENT_METHOD", method)

        for (numWorkers <- numWorkersList) {
          sys.props.put("NUM_WEAVERS", numWorkers.toString)
          sys.props.put("SPARK_CORES", numWorkers.toString)

          println(Console.MAGENTA + s"\n\n\n\n\n====================================================================================================================")
          println(s"   STARTING $method | FILE = $currentFileName | WORKERS = $numWorkers ")
          println(s"====================================================================================================================" + Console.RESET)

          val measured = scala.collection.mutable.ArrayBuffer[(RunResult, CompareConfig)]()
          for (rep <- 1 to repetitions) {
            val isWarmup = rep <= warmupReps
            val repStr = if (isWarmup) s"$rep(warmup)" else rep.toString
            println(Console.CYAN + s"\n==========================================================")
            if (isWarmup) println(s"    Executing Repetition $rep / $repetitions   [WARM-UP - excluded from the median]")
            else println(s"    Executing Repetition $rep / $repetitions")
            println("==========================================================" + Console.RESET)
            val res = runOnce(method, currentInputFile, currentKeyColumn, numWorkers, repStr, sleepingTime)
            if (!isWarmup) measured += res
          }

          // Median run by TOTAL wall clock (the rule of RyaJobs)
          if (measured.nonEmpty) {
            val (med, cfg) = measured.sortBy(_._1.totalSec).apply((measured.length - 1) / 2)
            PrintResult.printMedianMetrics(measuredReps, med)
            SaveResult.saveMetricsCsv(cfg, currentFileName, "Median", med)
          }
        }
      }
      println(Console.GREEN + s"\n>>> COMPLETED BENCHMARK FOR FILE = $currentFileName <<<" + Console.RESET)
    }
    println(Console.GREEN + s"\n>>> SORT+ALIGN-VS-SODA FINISHED SUCCESSFULLY." + Console.RESET)
  }
}
