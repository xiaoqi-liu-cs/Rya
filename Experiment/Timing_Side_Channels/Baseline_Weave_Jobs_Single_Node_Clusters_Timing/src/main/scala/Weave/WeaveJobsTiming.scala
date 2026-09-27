package Weave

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

// Manage time accumulators for Weave performance tracking.
// numWorkers is new in this Timing build: besides the nine global columns below, every column
// also gets a PerWorkerAcc, so the report can show what ONE worker spent instead of the average
// over all of them. The average is what hides a timing side channel.
class WeaveMetrics(val numWorkers: Int)(implicit sc: SparkContext) extends Serializable {
  // Every phase is measured as three disjoint parts (consume shuffle input / CPU / output build)
  // so that the CPU column is directly comparable with the other baselines. The `...TimeAcc`
  // accumulators keep measuring the TOTAL of the three.
  val histTimeAcc = sc.longAccumulator("Weave_HIST_Total")
  val histInAcc = sc.longAccumulator("Weave_HIST_In")
  val histOutAcc = sc.longAccumulator("Weave_HIST_Out")

  val allocTimeAcc = sc.longAccumulator("Weave_ALLOC_Total")
  val allocInAcc = sc.longAccumulator("Weave_ALLOC_In")
  val allocOutAcc = sc.longAccumulator("Weave_ALLOC_Out")

  val reducerJobTimeAcc = sc.longAccumulator("Weave_ReducerJob_Total")
  val reducerInAcc = sc.longAccumulator("Weave_ReducerJob_In")
  val reducerOutAcc = sc.longAccumulator("Weave_ReducerJob_Out")

  // ---------------------------------------------------------------------------------------------
  // The same nine columns, resolved per worker. Every add site charges BOTH, so the global columns
  // keep their exact previous meaning and the per-worker ones are pure addition.
  // ---------------------------------------------------------------------------------------------
  val histTimePw = PerWorkerAcc.register(sc, "Weave_HIST_Total_PerWorker", numWorkers)
  val histInPw = PerWorkerAcc.register(sc, "Weave_HIST_In_PerWorker", numWorkers)
  val histOutPw = PerWorkerAcc.register(sc, "Weave_HIST_Out_PerWorker", numWorkers)

  val allocTimePw = PerWorkerAcc.register(sc, "Weave_ALLOC_Total_PerWorker", numWorkers)
  val allocInPw = PerWorkerAcc.register(sc, "Weave_ALLOC_In_PerWorker", numWorkers)
  val allocOutPw = PerWorkerAcc.register(sc, "Weave_ALLOC_Out_PerWorker", numWorkers)

  val reducerJobTimePw = PerWorkerAcc.register(sc, "Weave_ReducerJob_Total_PerWorker", numWorkers)
  val reducerInPw = PerWorkerAcc.register(sc, "Weave_ReducerJob_In_PerWorker", numWorkers)
  val reducerOutPw = PerWorkerAcc.register(sc, "Weave_ReducerJob_Out_PerWorker", numWorkers)

  // Separate diagnostics; the historical elapsed-time columns above keep their meaning.
  val histRuntime = new PhaseRuntimeTiming("Weave_HIST", numWorkers)
  val allocRuntime = new PhaseRuntimeTiming("Weave_ALLOC", numWorkers)
  val reducerRuntime = new PhaseRuntimeTiming("Weave_ReducerJob", numWorkers)

  // Charge one duration to the global column AND to the worker that spent it. The call sites keep
  // passing a single expression, so the clock is still read exactly once per region, as before.
  def addHistTotal(d: Long): Unit = { histTimeAcc.add(d); histTimePw.addHere(d) }
  def addHistOut(d: Long): Unit = { histOutAcc.add(d); histOutPw.addHere(d) }
  def addAllocTotal(d: Long): Unit = { allocTimeAcc.add(d); allocTimePw.addHere(d) }
  def addAllocOut(d: Long): Unit = { allocOutAcc.add(d); allocOutPw.addHere(d) }
  def addReducerTotal(d: Long): Unit = { reducerJobTimeAcc.add(d); reducerJobTimePw.addHere(d) }
  def addReducerOut(d: Long): Unit = { reducerOutAcc.add(d); reducerOutPw.addHere(d) }
}

object WeaveJobs {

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
  // SparkContext Initializer based on Job Type
  // ===============================================================================================
  def initSparkContext(numWorkers: Int): SparkContext = {
    // For Spark Init
    val tmpJobType = sys.props.getOrElse("CURRENT_JOB", "").toLowerCase
    val tmpSparkCores = sys.props.getOrElse("SPARK_CORES", "4")

    // [Spark: Initialize Spark Context]
    // SPARK_COMPRESSION: "false" disables every Spark payload compressor.
    val sparkCompression: String = {
      val v = sys.props.getOrElse("SPARK_COMPRESSION", "false")
      if (v == null || v.trim.isEmpty) "false" else v.trim.toLowerCase
    }
    val sparkConf = new SparkConf()
      .setAppName(s"Weave-Jobs-$tmpJobType-Workers-$numWorkers")
      .setIfMissing("spark.master", s"local[$tmpSparkCores]")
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
    if (!sparkConf.get("spark.master").startsWith("local")) {
      sparkConf.set("spark.cores.max", numWorkers.toString)
      sparkConf.set("spark.scheduler.minRegisteredResourcesRatio", "1.0")
      sparkConf.set("spark.scheduler.maxRegisteredResourcesWaitingTime", "3600s")
    }
      // registerKryoClasses() also sets spark.serializer to Kryo, which would undo the JavaSerializer above.
      // .registerKryoClasses(Array(classOf[Array[Int]], classOf[Array[Array[String]]], classOf[Array[(Int, Int)]]))
      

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
            s"local.dir=${sys.props.getOrElse("spark.local.dir", "(default /tmp)")} " +
            s"maxHeap=${Runtime.getRuntime.maxMemory() / (1024 * 1024)}MB" + Console.RESET)

    // Make SparkContext implicit for metrics
    implicit val sc: SparkContext = new SparkContext(sparkConf)
    // Only print warning from Spark
    sc.setLogLevel("WARN")
    if (!sc.isLocal) prepareClusterExecutors(sc, numWorkers)
    
    // return sparkContext
    sc
  }

  // Verify that Spark really launches four independent executor JVMs.
  def prepareClusterExecutors(sc: SparkContext, numWorkers: Int): Unit = {
    val registered = sc.statusTracker.getExecutorInfos.length - 1 // exclude driver
    require(registered == numWorkers, s"Expected $numWorkers executors, registered $registered")
    val expectedMode = sys.props.getOrElse("TIMING_EXEC_MODE", "native")
    val reports = sc.parallelize(0 until numWorkers, numWorkers).barrier().mapPartitions { _ =>
      val mode = if (new File("/dev/attestation/attestation_type").exists) "sgx"
                 else if (new File("/dev/attestation").exists) "direct" else "native"
      Iterator((org.apache.spark.SparkEnv.get.executorId, mode))
    }.collect()
    val ids = reports.map(_._1).distinct
    require(ids.length == numWorkers, s"Barrier reached only ${ids.length}/$numWorkers distinct executors: ${reports.mkString(", ")}")
    if (expectedMode == "native" || expectedMode == "sgx")
      require(reports.forall(_._2 == expectedMode), s"Expected $expectedMode executor JVMs: ${reports.mkString(", ")}")
    println(s"[Cluster] $registered separate executors: ${reports.map(r => s"${r._1}=${r._2}").mkString(", ")}")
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
  // Main function with Loop Logic: InputFiles(ReducerJobs(NumWorkers(Repetitions)))
  // ===============================================================================================
  def main(args: Array[String]): Unit = {
    val dateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    println(Console.GREEN + s"\n>>> WEAVE-SPARK-JOBS Started at: ${LocalDateTime.now().format(dateFormatter)}" + Console.RESET)
    println("=========================================================================")
    // SparkSubmit loads this jar in an application loader. Keep it across the
    // SparkContexts created for repetitions and successive input files.
    val appClassLoader = Thread.currentThread().getContextClassLoader

    // Parse comma-separated strings for INPUT_FILES, and map with INPUT_DIRECTORY to get exact path
    val inputDir = sys.props.getOrElse("INPUT_DIRECTORY", "")
    val inputFilesStr = sys.props.getOrElse("INPUT_FILES", "Weaver_0.csv")
    // Map each file name to its absolute path immediately
    val inputFilesList = inputFilesStr.split(",").map(f => new java.io.File(inputDir, f.trim).getAbsolutePath)
    
    // Parse comma-separated strings for KEY_COLUMN_NAMES
    val keyColumnsStr = sys.props.getOrElse("KEY_COLUMN_NAMES", "id")
    val keyColumnsList = keyColumnsStr.split(",").map(_.trim)

    // Parse comma-separated strings for REDUCER_JOBS
    val reducerJobsStr = sys.props.getOrElse("REDUCER_JOBS", "")
    val reducerJobsList = reducerJobsStr.split(",").map(_.trim.toLowerCase)
    
    // Parse comma-separated strings for NUM_WORKERS
    val numWorkersStr = sys.props.getOrElse("NUM_WORKERS", "3")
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
          println(s"   STARTING WEAVE | FILE = $currentFileName | JOB = ${jobType.toLowerCase} | WORKERS = $numWorkers ")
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
            // Local mode: the executor is this JVM, so its memory probe starts here (-DMEMORY_MONITOR=true)
            EnclaveMemoryProbe.start()
	    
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
            
            // Load base Weave Config (will be dynamically reloaded for each InputFile, numWorkers and ReducerJob)
			val config = WeaveConfig.load(isPrint = true)
            // PUBLIC wire size of every weaver -> reducer pair: the largest encoded record, or ALLOC's dummy.
            // Same record format and wire shape as Opaque and the official Weave prototype.
            val recordBytes = math.max(recordsRDD.map(r => FixedLengthText.width(r._2)).max(),
                                       FixedLengthText.width(Array.fill(numFields)("DUMMY")))
            println(s"[Config] RECORD_BYTES         : $recordBytes   (FixedLengthText; every weaver -> reducer pair is padded to this width)\n")

            // Weave's per-key median emits min(k, n) slots per reducer, the same public length as Rya
            // k = number of distinct keys, computed exactly as RyaJobs computes numUniqueKeys
            val numUniqueKeys: Int =
              if (config.jobType == "median") recordsRDD.map(_._1).distinct().count().toInt else 0
	    
            // If checkCorrectness is enabled, we collect the Int Keys to the Driver for further checkCorrectness.
            var inKeys: Array[Int] = null
            var inRecords: Array[Array[String]] = null
            if (config.checkCorrectness) {
                inKeys = recordsRDD.map(_._1).collect()
                // Only the per-key median needs the input VALUES; Global Median is verified on the
                // KEY order alone.
                val jt = config.jobType.toLowerCase
                if (jt == "median" || jt == "perkeymedian") inRecords = recordsRDD.map(_._2).collect()
            }
            
            // Spark Accumulators to avoid attaching execution times to records.
            // The pre-protocol encoding pass is charged to ALLOC's output-build
            // column, matching the Rya arm's accounting.
            val metrics = new WeaveMetrics(numWorkers)

            // Instantiate Hardware Listener before materialising the byte cache so
            // its memory and serialization costs are visible in the end-to-end run.
            val hwListener = new HardwareListener()
            sc.addSparkListener(hwListener)

            // Encode before WeaveProtocol.  `recordsRDD` is kept only while
            // deriving public metadata and client-side correctness inputs; keeping
            // it through the weaver stage would retain every row as Array[String].
            // Release it before materialising the byte cache so the two full
            // representations never coexist in an executor.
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
                    // Same record format and wire shape as Opaque and the official Weave prototype.
                    buffer(bufferSize) = (key, FixedLengthText.encode(record, recordBytes))
                    bufferSize += 1
                  }
                  val elapsed = System.nanoTime() - started
                  metrics.allocTimeAcc.add(elapsed)
                  metrics.allocOutAcc.add(elapsed)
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
            // =================================


            // <<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<
            // <<<<< THE MASTER CLOCK STARTS: End-to-End Execution Started >>>>>
            val startTotalTime = System.nanoTime()

            println("\n[Step 0.5] Encoding fixed-length records before WEAVE Protocol ...")
            val encodedCount = recordsBytesRDD.count()
            require(encodedCount == nGlobalTotal,
              s"FixedLengthText encoding changed record count: $encodedCount != $nGlobalTotal")
            
            // Explicit type declaration before assigning
            // jobRunRDD is what the run triggers and times; jobResultRDD is the same result as
            // (key, record) for printing, checking and saving (see NonObliviousJobsFunctions.runReducerJob).
            var jobRunRDD: RDD[_] = null
            var jobResultRDD: RDD[(Int, Array[String])] = null
            var finalCollectedData: Array[(Int, Array[String])] = Array.empty
            
            // ===============================================================================================
            // Step 1: Execute WEAVE Protocol
            // ===============================================================================================
            println(s"\n[Step 1] Executing WEAVE Protocol ...")
            
            // finalReducerRDD: (Key, FixedLengthText bytes), already partitioned by reducer
            var (finalReducerRDD, globalHistogram) = WeaveProtocol.runWeave(recordsBytesRDD, config, numFields, nGlobalTotal, metrics, recordBytes)
            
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
            
            val resTuple = NonObliviousJobsFunctions.runReducerJob(
              config.jobType, finalReducerRDD, metrics, config.numReducers, config.docIDColumnIndex, numFields, nGlobalTotal,
              globalHistogram, config.alpha, config.delta,
              numUniqueKeys, config.beta, recordBytes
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
            // We force Spark to execute all transformations above (WEAVE Protocol + Reducer Job). 
            println(s"\n      [Lazy Evaluation] Triggering WEAVE Protocol + Reducer Job ...")
            if (jobRunRDD != null) jobRunRDD.count()
            
            // <<<<< THE MASTER CLOCK STOPS: End-to-End Execution Finished >>>>>
            val totalWallClock = System.nanoTime() - startTotalTime
            // >>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>

            // Using Thread.sleep(2000) guarantees the asynchronous SparkListener threads have enough time to flush the final GC and Shuffle metrics
            Thread.sleep(2000)
            
            
            // ===============================================================================================
            // Step 3: CheckCorrectness & SaveResult
            // ===============================================================================================
            // --- Check Correctness for WEAVE & REDUCER JOB ---
            if (config.checkCorrectness && inKeys != null) {
              // ============================
              // Check Correctness for WEAVE
              println(s"\n[Check Correctness 1] Checking Weave Balanced Allocation Result ...")
              val startCheckCorrectnessSec1 = System.nanoTime()
              // We ONLY need Keys and isDummy for checking correctness.
              // Stripping out the massive Array[String] BEFORE collecting to driver
              val verificationRDD = finalReducerRDD.map(_._1)
              var finalPartitions = verificationRDD.glom().collect()
              
              WeaveCheckCorrectness.checkALLOC(finalPartitions, inKeys)
              
              // Free temp check arrays
              for (rIdx <- 0 until config.numReducers) finalPartitions(rIdx) = null 
              finalPartitions = null
              println(f"      Finish in ${(System.nanoTime() - startCheckCorrectnessSec1)/1e9}%.4f s.")
              
              // ============================
              // Print Reducer Job Result
              println("\n[Print Result] Print Reducer Job Result ...")
              WeavePrintResult.printJobResults(config.jobType, jobResultRDD, finalCollectedData)

              // ============================
              // Check Correctness for Reducer Job
              println(s"\n[Check Correctness 2] Checking Reducer Job Result ...")
              val startCheckCorrectnessSec2 = System.nanoTime()
              NonObliviousJobsCheckCorrectness.runCheckCorrectness(config.jobType, jobResultRDD, finalCollectedData, inKeys, inRecords)
              inKeys = null
              inRecords = null
              println(f"      Finish in ${(System.nanoTime() - startCheckCorrectnessSec2)/1e9}%.4f s.")
            }
            
            // --- Save Reducer Job Result to Disk ---
            if (config.saveResult) {
              println("\n[Save Result] Each Reducer Saving Reducer-Job Result Locally ...")
              val saveResultSec = System.nanoTime()
              WeaveSaveResult.save(config, jobResultRDD, finalCollectedData, originalHeader, numFields)
              println(f"      Finish in ${(System.nanoTime() - saveResultSec)/1e9}%.4f s.")
            }
          
            
            // ===============================================================================================
            // Step 4: Performance Metrics Timing
            // ===============================================================================================
            // Calculate CPU Time
            def phase(name: String, totalAcc: Long, inAcc: Long, outAcc: Long, nodes: Double) =
              PhaseTime(name, inAcc / nodes / 1e9, (totalAcc - inAcc - outAcc) / nodes / 1e9, outAcc / nodes / 1e9)
            val phases = Seq(
              phase("HIST",  metrics.histTimeAcc.value,  metrics.histInAcc.value,  metrics.histOutAcc.value,  config.numWeavers.toDouble),
              phase("ALLOC", metrics.allocTimeAcc.value, metrics.allocInAcc.value, metrics.allocOutAcc.value, config.numWeavers.toDouble))
            val reducerPhase = phase("REDUCER", metrics.reducerJobTimeAcc.value, metrics.reducerInAcc.value, metrics.reducerOutAcc.value, config.numReducers.toDouble)

            // The SAME three columns, per worker, with no division by the worker count: slot k is
            // what worker k alone spent, and the last slot is what the driver spent. CPU is derived
            // the same way as above, per slot: CPU = total - in - out.
            def phasePerWorker(name: String, totalPw: PerWorkerAcc, inPw: PerWorkerAcc,
                               outPw: PerWorkerAcc): PhaseTimePerWorker = {
              val t = totalPw.seconds
              val i = inPw.seconds
              val o = outPw.seconds
              PhaseTimePerWorker(name, i, Array.tabulate(t.length)(k => t(k) - i(k) - o(k)), o)
            }
            val phasesPerWorker = Seq(
              phasePerWorker("HIST",  metrics.histTimePw,  metrics.histInPw,  metrics.histOutPw),
              phasePerWorker("ALLOC", metrics.allocTimePw, metrics.allocInPw, metrics.allocOutPw))
            val reducerPhasePerWorker =
              phasePerWorker("REDUCER", metrics.reducerJobTimePw, metrics.reducerInPw, metrics.reducerOutPw)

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
            WeavePrintResult.printMetrics(repStr, phases, reducerPhase, totalSec, 
                                          hwGCSec, hwReadMB, hwWriteMB, hwFetchSec, hwWriteTimeSec, 
                                          hwMemSpillMB, hwDiskSpillMB, hwSerTimeSec)
            // The per-worker breakdown this Timing build exists for.
            // How many REAL records the balanced allocation gave each reducer. The weavers each
            // derive this from the same Next-Fit pass over the global histogram, so replaying that
            // pass once here on the driver reproduces the column sums exactly. Without it the
            // reducer CPU column cannot be read: a reducer that owns no real record has nothing to
            // sort, and Weave's reducer branches on isDummy, so its CPU tracks the REAL count.
            val nrGlobalForReport =
              math.ceil((1.0 + config.delta) * config.alpha * nGlobalTotal / config.numReducers).toInt
            val (_, _, realCountsForReport) =
              WeaveProtocol.computeWeaveNextFitStrategy(globalHistogram, config.numReducers, nrGlobalForReport)

            WeavePrintResult.printPerWorkerMetrics(repStr, phasesPerWorker, reducerPhasePerWorker,
                                                   numWorkers, realCountsForReport)
            WeaveSaveResult.savePerWorkerCsv(config, currentFileName, repStr,
                                             phasesPerWorker, reducerPhasePerWorker,
                                             numWorkers, realCountsForReport)
            WeaveSaveResult.saveWorkerRuntimeCsv(config, currentFileName, repStr,
                                                 phasesPerWorker :+ reducerPhasePerWorker,
                                                 Seq(metrics.histRuntime, metrics.allocRuntime, metrics.reducerRuntime),
                                                 numWorkers)
            printMemoryBreakdown(hwListener, numWorkers)
            WeaveSaveResult.saveMetricsCsv(config, currentFileName, repStr, 
                                           phases, reducerPhase, totalSec, 
                                           hwGCSec, hwReadMB, hwWriteMB, hwFetchSec, hwWriteTimeSec,
                                           hwMemSpillMB, hwDiskSpillMB, hwSerTimeSec)
            
            // Stop Spark and Force GC aggressively at the end of EACH repetition
            println("  [Teardown] Stopping Spark Context for current Repetition...")
            // unpersist the RDDs might cause deadlock in SGX.
            if(jobResultRDD != null) { jobResultRDD = null }
            if(finalReducerRDD != null) { finalReducerRDD = null }
            if(jobRunRDD != null) { jobRunRDD = null }
            if(recordsBytesRDD != null) { recordsBytesRDD = null }
            if(recordsRDD != null) { recordsRDD = null }
            // Destroys the entire SparkContext & BlockManager.
            sc.stop()
            // Destroys the entire SparkContext & BlockMan
            // Spark's Tungsten engine dynamically generates classes. The Thread ContextClassLoader 
            // keeps references to these massive Native Metaspace objects. We MUST reset it.
            Thread.currentThread().setContextClassLoader(appClassLoader)
            finalCollectedData = Array.empty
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
          val dummyConfig = WeaveConfig.load(isPrint = false)
          WeavePrintResult.printMedianMetrics(dummyConfig, measuredReps, medianPhases, medianReducerPhase, medianTotalWallClock, medHwGC, medHwRead, medHwWrite, medHwFetch, medHwWriteTime, medHwMemSpill, medHwDiskSpill, medHwSerTime)
          WeaveSaveResult.saveMetricsCsv(dummyConfig, currentFileName, "Median", medianPhases, medianReducerPhase, medianTotalWallClock, medHwGC, medHwRead, medHwWrite, medHwFetch, medHwWriteTime, medHwMemSpill, medHwDiskSpill, medHwSerTime)
          
        } // End of outer numWorkers loop
      } // End of ReducerJobs loop
      println(Console.GREEN + s"\n>>> COMPLETED BENCHMARK FOR FILE = $currentFileName <<<" + Console.RESET)
    } // End of InputFiles list Loop
    println(Console.GREEN + s"\n>>> WEAVE-SPARK-JOBS FINISHED SUCCESSFULLY." + Console.RESET)
  }
}
