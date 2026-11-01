package Rya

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

// Manage time accumulators for Rya performance tracking
class RyaMetrics()(implicit sc: SparkContext) extends Serializable {
  // Every phase is measured as three disjoint parts, so that the CPU column is comparable across
  // the four baselines regardless of how much data each of them has to deserialise:
  //
  //   consume shuffle input : pulling records out of the Spark shuffle reader (deserialisation)
  //   CPU                   : the algorithm itself      = total - in - out
  //   output build          : materialising the tuples the shuffle writer will consume
  //
  // The `...TimeAcc` accumulators keep measuring the TOTAL of the three, exactly as before.
  val ohistTimeAcc = sc.longAccumulator("Rya_OHIST_Total")
  val ohistInAcc = sc.longAccumulator("Rya_OHIST_In")
  val ohistOutAcc = sc.longAccumulator("Rya_OHIST_Out")

  val oallocTimeAcc = sc.longAccumulator("Rya_OALLOC_Total")
  val oallocInAcc = sc.longAccumulator("Rya_OALLOC_In")
  val oallocOutAcc = sc.longAccumulator("Rya_OALLOC_Out")

  val reducerJobTimeAcc = sc.longAccumulator("Rya_ReducerJob_Total")
  val reducerInAcc = sc.longAccumulator("Rya_ReducerJob_In")
  val reducerOutAcc = sc.longAccumulator("Rya_ReducerJob_Out")
}

object RyaJobsClusters {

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

    val sgx = runtimeMode() != "native"   // driver and executors always share one runtime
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
  // Warmup OHIST and OALLOC to trigger full JIT compilation
  // ===============================================================================================
  def runJITWarmup(numReducers: Int, numWeavers: Int, alpha: Double, numFields: Int): Unit = {
    println(Console.YELLOW + "\n=== Starting JIT Compiler Warmup (OHIST + OALLOC) ===" + Console.RESET)
    val warmupSize = 16384
    val K = 512
    val warmupDataInts = Array.fill(warmupSize)(scala.util.Random.nextInt(K))
    val warmupKeys = (0 until K).toArray
    val warmupLocalHist = warmupKeys.map(k => warmupDataInts.count(_ == k))
    val warmupGlobalHist = warmupKeys.map(k => warmupDataInts.count(_ == k) * numWeavers)
    val warmupKeysArr = warmupDataInts
    // Weaver records are FixedLengthText bytes (see RyaProtocol, Step 1); 32 B holds this 2-field record and the dummy.
    val warmupRecordBytes = 32
    // Same record format and wire shape as Opaque and the official Weave prototype.
    val warmupRecordsArr = warmupDataInts.map(k => FixedLengthText.encode(Array(k.toString, "dummy"), warmupRecordBytes))

    for (_ <- 1 to 2) {
      // Warmup whichever histogram method OHIST_METHOD selects
      val ohistRes = HistogramMethod.run(warmupDataInts, warmupSize, K)
      // Warmup OALLOC
      // Zip warmup keys and records into an Iterator
      val warmupIter = warmupKeysArr.zip(warmupRecordsArr).iterator
      // Add '0' as a mock wIdx for JIT compilation warmup
      OALLOC.runOALLOC(warmupIter, warmupLocalHist, warmupGlobalHist, numReducers, numWeavers, alpha, numFields, warmupRecordBytes, warmupSize * numWeavers, 0)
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
      .setAppName(s"Rya-Jobs-$tmpJobType-Workers-$numWorkers")
      // Cross-node runs get spark.master (spark://<master>:7077) from SparkSubmit, and setMaster
      // would override it. local[N] remains the fallback for a single-machine `java -jar` run.
      .setIfMissing("spark.master", s"local[$tmpSparkCores]")
      // Critical Spark Reliability Configurations for massive loops
      .set("spark.ui.enabled", "false") // Prevent Spark Web UI from leaking massive DAG history in memory
      .set("spark.network.timeout", "1200s") // Prevent Netty Shuffle Fetch Deadlocks during heavy GC
      .set("spark.executor.heartbeatInterval", "100s") // Prevent executor silent drops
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

    // Cross-node: one Rya worker (weaver + reducer) = one executor = one enclave.
    if (!sparkConf.get("spark.master").startsWith("local")) {
      // Every executor has exactly one core (spark.executor.cores=1 in spark-defaults.conf), so
      // capping the application at numWorkers cores launches exactly numWorkers executors.
      sparkConf.set("spark.cores.max", numWorkers.toString)
      // Block in the SparkContext constructor until ALL of them have registered. The default ratio
      // (0) starts as soon as the first one arrives, and an SGX executor needs minutes to build its
      // enclave, so every run would otherwise start with a different number of workers.
      sparkConf.set("spark.scheduler.minRegisteredResourcesRatio", "1.0")
      sparkConf.set("spark.scheduler.maxRegisteredResourcesWaitingTime", "3600s")
      // Sample executor memory every second, so each task reports its peak heap (HardwareListener).
      // The default (0) samples only at heartbeats, every 100 s here, and misses the peaks.
      sparkConf.set("spark.executor.metrics.pollingInterval", "1s")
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

    implicit val sc: SparkContext = new SparkContext(sparkConf)
    // Only print warning from Spark
    sc.setLogLevel("WARN")

    // return sparkContext
    sc
  }

  // ===============================================================================================
  // Cross-node only: check the executors of a new SparkContext, then warm up their JIT
  // ===============================================================================================
  // The runtime this JVM is in: Gramine mounts /dev/attestation, and only inside an SGX enclave does
  // it contain attestation_type.
  def runtimeMode(): String =
    if (new File("/dev/attestation/attestation_type").exists) "sgx"
    else if (new File("/dev/attestation").exists) "direct"
    else "native"

  // System properties that are read INSIDE the executors. Executors only get them through
  // spark.executor.extraJavaOptions, and a missing one does not fail: it silently selects the
  // default algorithm.
  // BITONIC_VERSION is read by RecursiveBitonicSort.enabled inside every OSORT call; OALLOC_SECURITY and LAMBDA by
  // OALLOC (the per-pair quotas) inside every weaver.
  val ExecutorSideProps = Seq("OSORT_ALGO", "BITONIC_VERSION", "BITONIC_BLOCK_KB", "OCOMPACT_ALGO", "OSHUFFLE_ALGO", "OHIST_METHOD",
                              "OALLOC_SECURITY", "LAMBDA", "MEMORY_MONITOR")

  def prepareExecutors(numWorkers: Int)(implicit sc: SparkContext): Unit = {
    if (sc.isLocal) return

    // getExecutorInfos lists the driver as well.
    val registered = sc.statusTracker.getExecutorInfos.length - 1
    require(registered == numWorkers,
      s"only $registered of $numWorkers executors registered within spark.scheduler.maxRegisteredResourcesWaitingTime")

    // runJITWarmup must run where OHIST and OALLOC run. In local mode that is this JVM (see main);
    // across nodes it is every executor, a fresh JVM for every SparkContext. One task per executor:
    // each has a single core and all tasks are offered at once.
    val propKeys = ExecutorSideProps
    val reports = sc.parallelize(0 until numWorkers, numWorkers).mapPartitions { _ =>
      // Sample this enclave's memory from now on, so that [5] MEMORY BREAKDOWN sees the peak of
      // every phase and not just whatever a task boundary happened to catch.
      EnclaveMemoryProbe.start()
      runJITWarmup(4, 4, 1.5, 2)
      val env = org.apache.spark.SparkEnv.get
      Iterator((env.executorId, env.blockManager.blockManagerId.host, runtimeMode(),
                propKeys.map(k => s"$k=${sys.props.getOrElse(k, "")}").mkString(" ")))
    }.collect()

    val driverMode = runtimeMode()
    val driverProps = propKeys.map(k => s"$k=${sys.props.getOrElse(k, "")}").mkString(" ")
    val wrongMode = reports.filter(_._3 != driverMode)
    val wrongProps = reports.filter(_._4 != driverProps)
    require(wrongMode.isEmpty, s"executors not in driver's runtime '$driverMode': " +
      wrongMode.map(r => s"${r._2}/exec${r._1}=${r._3}").mkString(", "))
    require(wrongProps.isEmpty, s"executor algorithm properties differ from the driver ($driverProps): " +
      wrongProps.map(r => s"${r._2}/exec${r._1}: ${r._4}").mkString(", "))

    val warmed = reports.map(_._1).distinct.length
    val perHost = reports.groupBy(_._2).toSeq.sortBy(_._1).map { case (h, rs) => s"$h x${rs.length}" }.mkString(" | ")
    println(Console.GREEN + s"[Executors] $registered registered, all in runtime '$driverMode', algorithm properties match the driver" + Console.RESET)
    println(s"[Executors] JIT warm-up on $warmed executors: $perHost")
    if (warmed != numWorkers)
      println(Console.RED + s"[Warning] warm-up reached $warmed of $numWorkers executors" + Console.RESET)
  }


  // ===============================================================================================
  // Main function with Loop Logic: InputFiles(ReducerJobs(NumWorkers(Repetitions)))
  // ===============================================================================================
  def main(args: Array[String]): Unit = {
    val dateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    println(Console.GREEN + s"\n>>> RYA-SPARK-JOBS Started at: ${LocalDateTime.now().format(dateFormatter)}" + Console.RESET)
    println("=========================================================================")
    // The loader that sees RyaJobs.jar. Under `java -jar` it is the system class loader; under
    // SparkSubmit it is the child loader SparkSubmit put the JAR in, and the system loader cannot
    // see Rya classes. Restored after every sc.stop() (see Teardown).
    val appClassLoader = Thread.currentThread().getContextClassLoader

    // Parse comma-separated strings for INPUT_FILES, and map with INPUT_DIRECTORY to get exact path
    val inputDir = sys.props.getOrElse("INPUT_DIRECTORY", "")
    val inputFilesStr = sys.props.getOrElse("INPUT_FILES", "Weaver_0.csv")
    // Map each file name to its absolute path immediately
    val inputFilesList = inputFilesStr.split(",").map(f => new java.io.File(inputDir, f.trim).getAbsolutePath)
    // Parse NUM_UNIQUE_KEYS once here, so that a typo stops the run before the first experiment.
    NumUniqueKeys.validate(inputFilesList.length)

    // Parse comma-separated strings for KEY_COLUMN_NAMES
    val keyColumnsStr = sys.props.getOrElse("KEY_COLUMN_NAMES", "id")
    val keyColumnsList = keyColumnsStr.split(",").map(_.trim)

    // Parse comma-separated strings for REDUCER_JOBS
    val reducerJobsStr = sys.props.getOrElse("REDUCER_JOBS", "")
    val reducerJobsList = reducerJobsStr.split(",").map(j => RyaConfig.canonicalJob(j.trim.toLowerCase))
    // Before any input is read: every job must have the histogram method it is built with (OHIST_METHOD or
    // SAMPLING_METHOD; the run script only rejects both empty).
    reducerJobsList.foreach(RyaConfig.requireHistogramMethod)

    // Parse comma-separated strings for NUM_WORKERS
    val numWorkersStr = sys.props.getOrElse("NUM_WORKERS", sys.props.getOrElse("NUM_WEAVERS", "3"))
    val numWorkersList = numWorkersStr.split(",").map(_.trim.toInt)

    // Get repetition and sleepingTime for loop
    val repetitions = sys.props.getOrElse("REPETITIONS", "1").toInt

    // ===============================================================================================
    // WARM-UP REPETITION
    // The FIRST repetition of every experiment is a warm-up.
    // With REPETITIONS=1, the single run counts as a
    // measured run and the median degenerates to that run.
    // ===============================================================================================
    val warmupReps = if (repetitions >= 2) 1 else 0
    val measuredReps = repetitions - warmupReps
    if (warmupReps > 0)
      println(Console.YELLOW + s">>> Repetition 1 of $repetitions is a WARM-UP: it is printed and saved " +
              s"as '1(warmup)' but excluded from the median, which is taken over the remaining $measuredReps run(s)." + Console.RESET)
    val sleepingTime = sys.props.getOrElse("SLEEPING_TIME", "3000").toLong

    // ===============================================================================================
    // JVM Warmup, NumWeaver = NumReducer = 4, Alpha = 1.5, NumFields = 2
    // Warms THIS JVM, which only runs OHIST/OALLOC in local mode. Across nodes the executors are
    // warmed separately after every new SparkContext (prepareExecutors).
    // ===============================================================================================
    runJITWarmup(4, 4, 1.5, 2)

    // ===============================================================================================
    // Start Experiment Loop
    // ===============================================================================================
    // Outer Loop 1 - Iterate over Input Files
    for (fileIdx <- inputFilesList.indices) {
      val currentInputFile = inputFilesList(fileIdx)
      val currentFileName = new java.io.File(currentInputFile).getName // Extract just the name for clean logs/csv
      val currentKeyColumn = keyColumnsList(fileIdx)

      // Dynamically update the current Input File & corresponding Key Column Name
      sys.props.put("CURRENT_INPUT_FILE", currentInputFile)
      sys.props.put("CURRENT_KEY_COLUMN_NAME", currentKeyColumn)

      // Outer Loop 2 - Iterate over requested Reducer Jobs
      for (jobType <- reducerJobsList) {
        // Dynamically update current ReducerJob
        sys.props.put("CURRENT_JOB", jobType.toString)

        // Outer Loop 3 - Iterate over different cluster sizes (NUM_WORKERS)
        for (numWorkers <- numWorkersList) {
          // Dynamically update current NUM_WORKERS
          sys.props.put("NUM_WEAVERS", numWorkers.toString)
          sys.props.put("NUM_REDUCERS", numWorkers.toString)
          sys.props.put("SPARK_CORES", numWorkers.toString)

          println(Console.MAGENTA + s"\n\n\n\n\n====================================================================================================================")
          println(s"   STARTING RYA | FILE = $currentFileName | JOB = ${jobType.toLowerCase} | WORKERS = $numWorkers ")
          println(s"====================================================================================================================" + Console.RESET)

          // Using Arrays to collect metrics for averaging later
          // Record CPU time
          val phasesList = new Array[Seq[PhaseTime]](measuredReps)
          val reducerPhaseList = new Array[PhaseTime](measuredReps)
          val totalWallClockList = new Array[Double](measuredReps)
          // Record Hardware time
          val hwGCTimeList = new Array[Double](measuredReps)
          val hwShuffleReadList = new Array[Double](measuredReps)
          val hwShuffleWriteList = new Array[Double](measuredReps)
          val hwFetchWaitList = new Array[Double](measuredReps)
          val hwWriteTimeList = new Array[Double](measuredReps)
          val hwMemSpillList = new Array[Double](measuredReps)
          val hwDiskSpillList = new Array[Double](measuredReps)
          val hwSerTimeList = new Array[Double](measuredReps)

          // Inner Loop 4 Iterate over repetitions
          for (rep <- 1 to repetitions) {
            // Warm-up runs are executed and reported, but not collected for the median.
            val isWarmup = rep <= warmupReps
            val repStr = if (isWarmup) s"$rep(warmup)" else rep.toString

            println(Console.CYAN + s"\n==========================================================")
            if (isWarmup)
              println(s"    Executing Repetition $rep / $repetitions   [WARM-UP - excluded from the median]")
            else
              println(s"    Executing Repetition $rep / $repetitions")
            println("==========================================================" + Console.RESET)

            // ===============================================================================================
            // Step 0: Spark Initial & Load Initial Data
            // ===============================================================================================
            // [Spark: Initialize Spark Context]
            implicit val sc: SparkContext = initSparkContext(numWorkers)
            // Cross-node: all numWorkers executors up, in the driver's runtime, JIT warmed (no-op locally)
            prepareExecutors(numWorkers)

            // =================================
            // Distributed Loading Initial Data
            println(s"\n\n[Step 0] Distributed Loading Records from $currentFileName for Current Job: $jobType & Current Workers: $numWorkers ...\n")
            // Use Spark native textFile to read data in parallel across all workers.
            val rawTextRDD = sc.textFile(currentInputFile)
            val headerLine = rawTextRDD.first()
            val originalHeader = headerLine.split(",").map(_.trim)
            val numFields = originalHeader.length
            val keyColIdx = originalHeader.indexOf(currentKeyColumn)

            // Distributed parse: filter out header and extract Key and Record Array
            var recordsRDD = rawTextRDD.filter(line => line != headerLine).map { line =>
                val cols = line.split(",").map(_.trim)
                val key = cols(keyColIdx).toInt
                (key, cols)
            }.persist(StorageLevel.MEMORY_AND_DISK_SER) // Persist temporarily for multi-pass calculations

            // Trigger the Distributed Loading
            // Get number of total records
            val nGlobalTotal = recordsRDD.count().toInt
            // Rya requires numUniqueKeys for OHIST allocation
            // "auto" (default) runs the same distinct-key scan as before; a declared k ("=n", "=n/<d>"
            // or an integer) is used directly and the scan is skipped. See NumUniqueKeys.scala.
            val (numUniqueKeys, numUniqueKeysNote) = NumUniqueKeys.resolve(fileIdx, inputFilesList.length, nGlobalTotal,
              recordsRDD.map(_._1).distinct().count().toInt)
            val numUniqueKeysDeclared = NumUniqueKeys.isDeclared(fileIdx, inputFilesList.length)
            println(Console.YELLOW + s"[Config] NUM_UNIQUE_KEYS      : k = $numUniqueKeys   ($numUniqueKeysNote; n = $nGlobalTotal)" + Console.RESET)
            // SaveResult writes k into the NUM_UNIQUE_KEYS column, also for the Median row, whose config
            // is a dummy; the property is set like CURRENT_INPUT_FILE and CURRENT_JOB above.
            sys.props.put("CURRENT_NUM_UNIQUE_KEYS", numUniqueKeys.toString)

            // Load base Rya Config (will be dynamically reloaded for each InputFile, numWorkers and ReducerJob)
            val config = RyaConfig.load(nGlobalTotal, numUniqueKeys, isPrint = true)
            // The pair shipped is the 1-field record "1" (HistogramCount's map), so no record payload crosses
            // the network; shipFields = 1 is what the protocol's dummies are built with.
            val keyOnly = config.jobType == RyaConfig.HISTOGRAM_K_N
            val shipFields = if (keyOnly) 1 else numFields
            val recordBytes =
              if (keyOnly) math.max(FixedLengthText.width(Array("1")), FixedLengthText.width(Array("DUMMY")))
              else
                         math.max(recordsRDD.map(r => FixedLengthText.width(r._2)).max(),
                                       FixedLengthText.width(Array.fill(numFields)("DUMMY")))
            println(s"[Config] RECORD_BYTES         : $recordBytes   (FixedLengthText; every weaver -> reducer pair is padded to this width)\n")

            // If checkCorrectness is enabled, we collect the Int Keys to the Driver for further checkCorrectness.
            var inKeys: Array[Int] = null
            var globalKeys: Array[Int] = null
            // Only the per-key jobs need the input VALUES; collecting them for every job would
            // double the driver-side memory of a correctness run for no benefit.
            var inRecords: Array[Array[String]] = null
            if (config.checkCorrectness) {
                inKeys = recordsRDD.map(_._1).collect()
                // Global Median is verified on the KEY order alone, so it needs no input values.
                val jt = config.jobType.toLowerCase
                if (jt == "median" || jt == "perkeymedian") inRecords = recordsRDD.map(_._2).collect()
                // Only used for checkCorrectness, thus not violate obliviousness
                globalKeys = inKeys.distinct.sorted
            }

            // Spark Accumulators to avoid attaching execution times to records
            val metrics = new RyaMetrics()

            // Instantiate Hardware Listener into current Spark Context
            val hwListener = new HardwareListener()
            sc.addSparkListener(hwListener)

            // Encode before RyaProtocol.  `recordsRDD` is kept only while deriving public
            // metadata and client-side correctness inputs; retaining it through the weaver
            // stage would keep every record as Array[String].  Release that cache before
            // materialising the byte cache, so the two full representations never coexist.
            // The encoding pass starts after startTotalTime and remains charged to OALLOC's
            // fixed-length output-build column, preserving both end-to-end honesty and the
            // historical phase attribution.
            var recordsBytesRDD: RDD[(Int, Array[Byte])] = recordsRDD.mapPartitions { iter =>
              val chunkSize = 65536
              val buffer = new Array[(Int, Array[Byte])](chunkSize)
              new Iterator[(Int, Array[Byte])] {
                private var bufferSize = 0
                private var bufferPtr = 0

                private def loadNextChunk(): Unit = {
                  bufferSize = 0
                  bufferPtr = 0
                  val started = System.nanoTime()
                  while (iter.hasNext && bufferSize < chunkSize) {
                    val (key, record) = iter.next()
                    // histogram-k=n: (key, "1"), a FRESH array per record - one shared
                    // reference would serialize shorter than the separate dummy objects and leak the reals.
                    buffer(bufferSize) = (key, FixedLengthText.encode(if (keyOnly) Array("1") else record, recordBytes))
                    bufferSize += 1
                  }
                  val elapsed = System.nanoTime() - started
                  metrics.oallocTimeAcc.add(elapsed)
                  metrics.oallocOutAcc.add(elapsed)
                }

                override def hasNext: Boolean = {
                  if (bufferPtr >= bufferSize) loadNextChunk()
                  bufferPtr < bufferSize
                }

                override def next(): (Int, Array[Byte]) = {
                  if (!hasNext) throw new NoSuchElementException("End of encoded records")
                  val result = buffer(bufferPtr)
                  buffer(bufferPtr) = null
                  bufferPtr += 1
                  result
                }
              }
            }.persist(StorageLevel.MEMORY_AND_DISK_SER)

            recordsRDD.unpersist(blocking = true)
            recordsRDD = null
            println("          [JVM] Released parsed Array[String] cache before fixed-length encoding.")
            forceGcAndCooldown(4000)

            // <<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<
            // <<<<< Start the Total Master clock for the entire pipeline after Spark I/O >>>>>
            val startTotalTime = System.nanoTime()

            println("\n[Step 0.5] Encoding fixed-length records before RYA Protocol ...")
            val encodedCount = recordsBytesRDD.count()
            require(encodedCount == nGlobalTotal,
              s"FixedLengthText encoding changed record count: $encodedCount != $nGlobalTotal")

            // Explicit type declaration before assigning
            // jobRunRDD is what the run triggers and times; jobResultRDD is the same result as
            // (key, record) for printing, checking and saving (see JobsFunctions.runReducerJob).
            var jobRunRDD: RDD[_] = null
            var jobResultRDD: RDD[(Int, Array[String])] = null
            var finalCollectedData: Array[(Int, Array[String])] = Array.empty

            // ===============================================================================================
            // Step 1: Execute Rya Protocol
            // ===============================================================================================
            println(s"\n[Step 1] Executing RYA Protocol ...")

            // finalReducerRDD: (Key, FixedLengthText bytes), already partitioned by reducer
            // SAMPLING=false: RyaProtocol, the version used so far (unchanged). SAMPLING=true: there is no
            // k-slot histogram, so globalHistogram is null; real_counts is exact in both.
            var sampledDiag: SampledDiag = null
            var (finalReducerRDD, globalHistogram, realCounts) =
              if (config.sampling) {
                val (rdd, rc, diag) = RyaProtocolSampling.runRya(recordsBytesRDD, config, shipFields, metrics, nGlobalTotal, recordBytes)
                sampledDiag = diag
                (rdd, null: Array[Int], rc)
              } else RyaProtocol.runRya(recordsBytesRDD, config, numFields, numUniqueKeys, metrics, nGlobalTotal, recordBytes)

            // In industry, DO NOT persist an RDD unless it is strictly consumed by MULTIPLE downstream actions.
            // finalReducerRDD will be used in checkCorrectness, thus we persist it to prevent recomputations of Weave Protocol.
            if (config.checkCorrectness || config.storeInCache) {
              println(s"      [Lazy Evaluation] STORE_IN_CACHE=${config.storeInCache}. Persisting result from WEAVE Protocol 'finalReducerRDD' for further use.")
              // Replaced .cache() with serialized Memory & Disk persist if memory is not enough!
              // .cache() (MEMORY_ONLY) stores deserialized Tuples which inflate by 3x-4x in JVM, causing brutal GC eviction loops.
              // MEMORY_AND_DISK_SER compresses them into tightly packed byte arrays and safely spills to disk!
              finalReducerRDD.persist(StorageLevel.MEMORY_AND_DISK_SER)
            }


            // ===============================================================================================
            // Step 2: Execute Reducer-Side Jobs
            // ===============================================================================================
            println(s"\n[Step 2] Executing Reducer-Side Job: ${config.jobType} ...")

            val resTuple = JobsFunctions.runReducerJob(
              config.jobType, finalReducerRDD, metrics, config.numReducers,
              nGlobalTotal, globalHistogram, realCounts, config.alpha, config.docIDColumnIndex,
              numFields, recordBytes
            )
            jobRunRDD = resTuple._1
            jobResultRDD = resTuple._2
            finalCollectedData = resTuple._3

            // jobResultRDD will be used in checkCorrectness & saveResult, thus we persist it to prevent recomputations of ReducerJob.
            if (config.checkCorrectness || config.saveResult || config.storeInCache) {
              if (jobRunRDD != null) {
                println(s"      [Lazy Evaluation] STORE_IN_CACHE=${config.storeInCache}. Persisting result from Reducer-Side Job 'jobResultRDD' for further use.")
                // Persisting what the run computes also serves jobResultRDD, which is derived from it lazily.
                jobRunRDD.persist(StorageLevel.MEMORY_AND_DISK_SER)
              }
            }


            // ===============================================================================================
            // Trigger the above 2 operations
            // ===============================================================================================
            // We force Spark to execute all transformations above (RYA Protocol + Reducer Job).
            println(s"\n      [Lazy Evaluation] Triggering RYA Protocol + Reducer Job ...")
            if (jobRunRDD != null) jobRunRDD.count()

            // <<<<< THE MASTER CLOCK STOPS: End-to-End Execution Finished >>>>>
            val totalWallClock = System.nanoTime() - startTotalTime
            // >>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>

            // Using Thread.sleep(2000) guarantees the asynchronous SparkListener threads have enough time to flush the final GC and Shuffle metrics
            Thread.sleep(2000)

            // A declared k is not checked against the data before the run, so check after the timed
            // region that the histogram still counts all n records (a k below the key domain does not).
            // SAMPLING: a sampled run has no k-slot histogram to sum.
            if (numUniqueKeysDeclared && globalHistogram != null) NumUniqueKeys.checkHistogramSum(globalHistogram, nGlobalTotal)


            // ===============================================================================================
            // Step 3: CheckCorrectness & SaveResult
            // ===============================================================================================
            // --- Check Correctness for RYA & REDUCER JOB ---
            if (config.checkCorrectness && inKeys != null) {
              // ============================
              // Check Correctness for RYA
              println(s"\n[Check Correctness 1] Checking Rya OHIST Result ...")
              val startCheckCorrectnessSec0 = System.nanoTime()
              // checkOHISTGlobal pairs histogram slot i with the i-th distinct key, so it needs
              // k == number of distinct keys. A declared k can be larger (absent keys have count 0)
              // or, by mistake, smaller; both are checked key by key instead.
              // SAMPLING: a sampled run checks its sampled histogram instead.
              if (sampledDiag != null)
                SampledCheckCorrectness.checkHistogram(inKeys, sampledDiag)
              else
              if (globalHistogram.length == globalKeys.length)
                RyaCheckCorrectness.checkOHISTGlobal(inKeys, globalHistogram, globalKeys)
              else
                NumUniqueKeys.checkGlobalHistogram(inKeys, globalHistogram)
              // Free Memory
              globalKeys = null
              println(f"      Finish in ${(System.nanoTime() - startCheckCorrectnessSec0)/1e9}%.4f s.")

              println(s"\n[Check Correctness 1] Checking Rya OALLOC Result ...")
              val startCheckCorrectnessSec1 = System.nanoTime()
              // We ONLY need Keys and isDummy for checking correctness.
              // Stripping out the massive Array[String] BEFORE collecting to driver
              val verificationRDD = finalReducerRDD.map(_._1)
              var finalPartitions = verificationRDD.glom().collect()

              RyaCheckCorrectness.checkOALLOC(finalPartitions, inKeys)
              // SAMPLING: exact real_counts, n_r pairs per reducer, key ranges.
              if (sampledDiag != null) SampledCheckCorrectness.checkAllocation(finalPartitions, realCounts, sampledDiag)

              // Free temp check arrays
              for (rIdx <- 0 until config.numReducers) finalPartitions(rIdx) = null
              finalPartitions = null
              println(f"      Finish in ${(System.nanoTime() - startCheckCorrectnessSec1)/1e9}%.4f s.")

              // ============================
              // Print Reducer Job Result
              println("\n[Print Result] Print Reducer Job Result ...")
              PrintResult.printJobResults(config.jobType, jobResultRDD, finalCollectedData)

              // ============================
              // Check Correctness for Reducer Job
              println(s"\n[Check Correctness 2] Checking Reducer Job Result ...")
              val startCheckCorrectnessSec2 = System.nanoTime()
              JobsCheckCorrectness.runCheckCorrectness(config.jobType, jobResultRDD, finalCollectedData, inKeys, inRecords)
              inKeys = null
              inRecords = null
              println(f"      Finish in ${(System.nanoTime() - startCheckCorrectnessSec2)/1e9}%.4f s.")
            }

            // --- Save Reducer Job Result to Disk ---
            if (config.saveResult) {
              println("\n[Save Result] Each Reducer Saving Reducer-Job Result Locally ...")
              val saveResultSec = System.nanoTime()
              SaveResultClusters.save(config, jobResultRDD, finalCollectedData, originalHeader, numFields)
              println(f"      Finish in ${(System.nanoTime() - saveResultSec)/1e9}%.4f s.")
            }


            // ===============================================================================================
            // Step 4: Performance Metrics Timing
            // ===============================================================================================
            // Calculate CPU Time
            val w = config.numWeavers.toDouble
            val r = config.numReducers.toDouble
            def phase(name: String, totalAcc: Long, inAcc: Long, outAcc: Long, nodes: Double) =
              PhaseTime(name, inAcc / nodes / 1e9, (totalAcc - inAcc - outAcc) / nodes / 1e9, outAcc / nodes / 1e9)
            val phases = Seq(
              phase("OHIST",  metrics.ohistTimeAcc.value,  metrics.ohistInAcc.value,  metrics.ohistOutAcc.value,  w),
              phase("OALLOC", metrics.oallocTimeAcc.value, metrics.oallocInAcc.value, metrics.oallocOutAcc.value, w))
            val reducerPhase =
              phase("REDUCER", metrics.reducerJobTimeAcc.value, metrics.reducerInAcc.value, metrics.reducerOutAcc.value, r)
            val totalSec = totalWallClock / 1e9
            // Calculate Hardware Time
            val hwGCSec   = hwListener.totalGCTime / 1000.0
            val hwReadMB  = hwListener.totalShuffleReadBytes / 1024.0 / 1024.0
            val hwWriteMB = hwListener.totalShuffleWriteBytes / 1024.0 / 1024.0
            val hwFetchSec = hwListener.totalFetchWaitTime / 1000.0
            val hwWriteTimeSec = hwListener.totalWriteTime / 1e9
            val hwMemSpillMB = hwListener.totalMemoryBytesSpilled / 1024.0 / 1024.0
            val hwDiskSpillMB = hwListener.totalDiskBytesSpilled / 1024.0 / 1024.0
            val hwSerTimeSec = hwListener.totalResultSerializationTime / 1000.0

            // Store for Median Calculation.
            // The warm-up repetition is skipped here, so the arrays hold exactly the
            // `measuredReps` runs that the median is computed over.
            if (!isWarmup) {
              val idx = rep - 1 - warmupReps
              // CPU Time
              phasesList(idx) = phases; reducerPhaseList(idx) = reducerPhase
              totalWallClockList(idx) = totalSec
              // Hardware Time
              hwGCTimeList(idx) = hwGCSec; hwShuffleReadList(idx) = hwReadMB; hwShuffleWriteList(idx) = hwWriteMB
              hwFetchWaitList(idx) = hwFetchSec; hwWriteTimeList(idx) = hwWriteTimeSec
              hwMemSpillList(idx) = hwMemSpillMB; hwDiskSpillList(idx) = hwDiskSpillMB; hwSerTimeList(idx) = hwSerTimeSec
            }

            // Print and Save single repetition metrics
            PrintResult.printMetrics(repStr, phases, reducerPhase, totalSec,
                                     hwGCSec, hwReadMB, hwWriteMB, hwFetchSec, hwWriteTimeSec,
                                     hwMemSpillMB, hwDiskSpillMB, hwSerTimeSec)
            printMemoryBreakdown(hwListener, numWorkers)
            SaveResultClusters.saveMetricsCsv(config, currentFileName, repStr, phases, reducerPhase, totalSec,
                                      hwGCSec, hwReadMB, hwWriteMB, hwFetchSec, hwWriteTimeSec,
                                      hwMemSpillMB, hwDiskSpillMB, hwSerTimeSec)


            // Stop Spark and Force GC aggressively at the end of EACH repetition
            println("  [Teardown] Stopping Spark Context for current Repetition...")
            // unpersist the RDDs might cause deadlock in SGX.
            if(jobRunRDD != null) { jobRunRDD = null }
            if(jobResultRDD != null) { jobResultRDD = null }
            if(finalReducerRDD != null) { finalReducerRDD = null }
            if(recordsRDD != null) { recordsRDD = null }
            if(recordsBytesRDD != null) { recordsBytesRDD = null }
            // Destroys the entire SparkContext & BlockManager.
            sc.stop()
            // Spark's Tungsten engine dynamically generates classes. The Thread ContextClassLoader
            // keeps references to these massive Native Metaspace objects. We MUST reset it.
            // Reset to the loader main() started with, not the system loader: under SparkSubmit
            // only that one can load Rya classes for the next SparkContext.
            Thread.currentThread().setContextClassLoader(appClassLoader)
            finalCollectedData = Array.empty
            globalHistogram = null
            // This is vital for Netty to close TCP sockets and for OS to reclaim Kryo Direct Memory.
            forceGcAndCooldown(sleepingTime) // Configure in run.sh
          } // End of Repetition Loop

          // ===============================================================================================
          // Summary & Logging Section
          // ===============================================================================================
          // Index of the measured run whose TOTAL time is the median.
          val medianIdx = {
            val n = totalWallClockList.length
            if (n == 0) 0
            else totalWallClockList.zipWithIndex.sortBy(_._1).apply((n - 1) / 2)._2
          }
          // CPU Time
          val medianPhases = phasesList(medianIdx)
          val medianReducerPhase = reducerPhaseList(medianIdx)
          val medianTotalWallClock = totalWallClockList(medianIdx)
          // Hardware Time
          val medHwGC = hwGCTimeList(medianIdx)
          val medHwRead = hwShuffleReadList(medianIdx)
          val medHwWrite = hwShuffleWriteList(medianIdx)
          val medHwFetch = hwFetchWaitList(medianIdx)
          val medHwWriteTime = hwWriteTimeList(medianIdx)
          val medHwMemSpill = hwMemSpillList(medianIdx)
          val medHwDiskSpill = hwDiskSpillList(medianIdx)
          val medHwSerTime = hwSerTimeList(medianIdx)

          // Print and Save Median metrics
          val dummyConfig = RyaConfig.load(100, 10, isPrint = false)
          PrintResult.printMedianMetrics(dummyConfig, measuredReps, medianPhases, medianReducerPhase, medianTotalWallClock, medHwGC, medHwRead, medHwWrite, medHwFetch, medHwWriteTime, medHwMemSpill, medHwDiskSpill, medHwSerTime)
          SaveResultClusters.saveMetricsCsv(dummyConfig, currentFileName, "Median", medianPhases, medianReducerPhase, medianTotalWallClock, medHwGC, medHwRead, medHwWrite, medHwFetch, medHwWriteTime, medHwMemSpill, medHwDiskSpill, medHwSerTime)

        } // End of outer numWorkers loop
      } // End of ReducerJobs loop
      println(Console.GREEN + s"\n>>> COMPLETED BENCHMARK FOR FILE = $currentFileName <<<" + Console.RESET)
    } // End of InputFiles list Loop
    println(Console.GREEN + s"\n>>> RYA-SPARK-JOBS FINISHED SUCCESSFULLY." + Console.RESET)
  }
}
