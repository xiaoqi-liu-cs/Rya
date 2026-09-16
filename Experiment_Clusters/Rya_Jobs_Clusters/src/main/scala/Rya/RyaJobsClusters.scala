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
import org.apache.spark.scheduler.{SparkListener, SparkListenerStageCompleted, SparkListenerTaskEnd, StageInfo}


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
  // Peak JVM heap in use on each executor while its tasks ran, sampled every
  // spark.executor.metrics.pollingInterval. "In use" includes garbage not collected yet, so it bounds
  // the live data from above rather than measuring it.
  val peakHeapByExecutor = scala.collection.mutable.HashMap.empty[String, Long]

  override def onTaskEnd(taskEnd: SparkListenerTaskEnd): Unit = {
    val m = taskEnd.taskExecutorMetrics
    if (m != null) {
      val heap = m.getMetricValue("JVMHeapMemory")
      val id = taskEnd.taskInfo.executorId
      if (heap > peakHeapByExecutor.getOrElse(id, 0L)) peakHeapByExecutor(id) = heap
    }
  }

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
    val warmupRecordsArr = warmupDataInts.map(k => Array(k.toString, "dummy"))
    
    for (_ <- 1 to 2) {
      // Warmup whichever histogram method OHIST_METHOD selects
      val ohistRes = HistogramMethod.run(warmupDataInts, warmupSize, K)
      // Warmup OALLOC
      // Zip warmup keys and records into an Iterator
      val warmupIter = warmupKeysArr.zip(warmupRecordsArr).iterator
      // Add '0' as a mock wIdx for JIT compilation warmup
      OALLOC.runOALLOC(warmupIter, warmupLocalHist, warmupGlobalHist, numReducers, numWeavers, alpha, numFields, warmupSize * numWeavers, 0)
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
      // Enable high-performance Kryo serialization
      .set("spark.serializer", "org.apache.spark.serializer.KryoSerializer")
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
      .registerKryoClasses(Array(classOf[Array[Int]], classOf[Array[Array[String]]], classOf[Array[(Int, Int)]]))
      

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
  val ExecutorSideProps = Seq("OSORT_ALGO", "BITONIC_BLOCK_KB", "OCOMPACT_ALGO", "OSHUFFLE_ALGO", "OHIST_METHOD")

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
    
    // Parse comma-separated strings for KEY_COLUMN_NAMES
    val keyColumnsStr = sys.props.getOrElse("KEY_COLUMN_NAMES", "id")
    val keyColumnsList = keyColumnsStr.split(",").map(_.trim)

    // Parse comma-separated strings for REDUCER_JOBS
    val reducerJobsStr = sys.props.getOrElse("REDUCER_JOBS", "")
    val reducerJobsList = reducerJobsStr.split(",").map(_.trim.toLowerCase)
    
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
            val numUniqueKeys = recordsRDD.map(_._1).distinct().count().toInt

            // Load base Rya Config (will be dynamically reloaded for each InputFile, numWorkers and ReducerJob)
			val config = RyaConfig.load(nGlobalTotal, numUniqueKeys, isPrint = true)
            // PUBLIC wire size of every weaver -> reducer pair: the largest encoded record, or OALLOC's dummy.
            val recordBytes = math.max(recordsRDD.map(r => FixedLengthRecord.size(r._2)).max(),
                                       FixedLengthRecord.size(Array.fill(numFields)("DUMMY")))
            println(s"[Config] RECORD_BYTES         : $recordBytes   (every weaver -> reducer pair is padded to this size)\n")
	    
            // If checkCorrectness is enabled, we collect the Int Keys to the Driver for further checkCorrectness.
            var inKeys: Array[Int] = null
            var globalKeys: Array[Int] = null
            // Only the per-key jobs need the input VALUES; collecting them for every job would
            // double the driver-side memory of a correctness run for no benefit.
            var inRecords: Array[Array[String]] = null
            if (config.checkCorrectness) {
                inKeys = recordsRDD.map(_._1).collect()
                if (config.jobType.toLowerCase == "median") inRecords = recordsRDD.map(_._2).collect()
                // Only used for checkCorrectness, thus not violate obliviousness
                globalKeys = inKeys.distinct.sorted
            }
            
            // Quick Free Memory after loading data, before executing & recording RYA Protocol
            println("          [JVM] Quick Free Memory after loading data.")
            forceGcAndCooldown(4000)
            // =================================
            
            
            // <<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<
            // <<<<< Start the Total Master clock for the entire pipeline after Spark I/O >>>>>
            val startTotalTime = System.nanoTime()

            // Spark Accumulators to avoid attaching execution times to records
            val metrics = new RyaMetrics()
            
            // Instantiate Hardware Listener into current Spark Context
            val hwListener = new HardwareListener()
            sc.addSparkListener(hwListener)
          
            // Explicit type declaration before assigning
            var jobResultRDD: RDD[(Int, Array[String])] = null
            var finalCollectedData: Array[(Int, Array[String])] = Array.empty
            
            // ===============================================================================================
            // Step 1: Execute Rya Protocol
            // ===============================================================================================
            println(s"\n[Step 1] Executing RYA Protocol ...")
            
            // Note: finalReducerRDD_Raw contains Tuple: (ReducerID, (Key, RecordArray))
            var (finalReducerRDD_Raw, globalHistogram) = RyaProtocol.runRya(recordsRDD, config, numFields, numUniqueKeys, metrics, nGlobalTotal, recordBytes)
            // By extracting only the .values, we transform the structure to RDD[(Int, Array[String])]: (Key, RecordArray)
            var finalReducerRDD = finalReducerRDD_Raw.values
            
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
              nGlobalTotal, globalHistogram, config.alpha, config.docIDColumnIndex, numFields
            )
            jobResultRDD = resTuple._1
            finalCollectedData = resTuple._2
            
            // jobResultRDD will be used in checkCorrectness & saveResult, thus we persist it to prevent recomputations of ReducerJob.
            if (config.checkCorrectness || config.saveResult || config.storeInCache) {
              if (jobResultRDD != null) {
                println(s"      [Lazy Evaluation] STORE_IN_CACHE=${config.storeInCache}. Persisting result from Reducer-Side Job 'jobResultRDD' for further use.")
                jobResultRDD.persist(StorageLevel.MEMORY_AND_DISK_SER)
              }
            }
            
            
            // ===============================================================================================
            // Trigger the above 2 operations
            // ===============================================================================================
            // We force Spark to execute all transformations above (RYA Protocol + Reducer Job). 
            println(s"\n      [Lazy Evaluation] Triggering RYA Protocol + Reducer Job ...")
            if (jobResultRDD != null) jobResultRDD.count()
            
            // <<<<< THE MASTER CLOCK STOPS: End-to-End Execution Finished >>>>>
            val totalWallClock = System.nanoTime() - startTotalTime
            // >>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>

            // Using Thread.sleep(2000) guarantees the asynchronous SparkListener threads have enough time to flush the final GC and Shuffle metrics
            Thread.sleep(2000)
            
            
            // ===============================================================================================
            // Step 3: CheckCorrectness & SaveResult
            // ===============================================================================================
            // --- Check Correctness for RYA & REDUCER JOB ---
            if (config.checkCorrectness && inKeys != null) {
              // ============================
              // Check Correctness for RYA
              println(s"\n[Check Correctness 1] Checking Rya OHIST Result ...")
              val startCheckCorrectnessSec0 = System.nanoTime()
              RyaCheckCorrectness.checkOHISTGlobal(inKeys, globalHistogram, globalKeys)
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
            if (hwListener.peakHeapByExecutor.nonEmpty) {
              val peaks = hwListener.peakHeapByExecutor.values.map(_ / 1024.0 / 1024.0 / 1024.0)
              println(f"[5] EXECUTOR JVM HEAP (peak in use since loading, incl. uncollected garbage): " +
                      f"max ${peaks.max}%.2f GB, mean ${peaks.sum / peaks.size}%.2f GB over ${peaks.size} executors")
            }
            SaveResultClusters.saveMetricsCsv(config, currentFileName, repStr, phases, reducerPhase, totalSec, 
                                      hwGCSec, hwReadMB, hwWriteMB, hwFetchSec, hwWriteTimeSec,
                                      hwMemSpillMB, hwDiskSpillMB, hwSerTimeSec)
            
            
            // Stop Spark and Force GC aggressively at the end of EACH repetition
            println("  [Teardown] Stopping Spark Context for current Repetition...")
            // unpersist the RDDs might cause deadlock in SGX.
            if(jobResultRDD != null) { jobResultRDD = null }
            if(finalReducerRDD != null) { finalReducerRDD = null }
            if(finalReducerRDD_Raw != null) { finalReducerRDD_Raw = null }
            if(recordsRDD != null) { recordsRDD = null }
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
