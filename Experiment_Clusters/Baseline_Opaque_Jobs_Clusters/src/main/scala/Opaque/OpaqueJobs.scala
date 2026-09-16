package Opaque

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
import org.apache.spark.scheduler.{SparkListener, SparkListenerStageCompleted, StageInfo}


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

// Manage time accumulators for Opaque performance tracking.
class OpaqueMetrics()(implicit sc: SparkContext) extends Serializable {
  // Column sort is measured as the three parts every baseline reports:
  //   consume shuffle input : rebuilding a destination column from the shuffle reader
  //   CPU                   : the four intra-machine sorts of Sec. 5.1.1 (steps 1,3,5,7)
  //   output build          : constructing the routing tuples the shuffle writer consumes
  // Opaque performs these five times (one layout round plus the four column-sort rounds), which is
  // why its in/out columns are large while its CPU column is only the sorts.
  val sortTimeAcc = sc.longAccumulator("Opaque_ColumnSort_CPU")
  val shuffleInAcc = sc.longAccumulator("Opaque_ColumnSort_In")
  val shuffleOutAcc = sc.longAccumulator("Opaque_ColumnSort_Out")

  val reducerJobTimeAcc = sc.longAccumulator("Opaque_ReducerJob_Total")
  val reducerInAcc = sc.longAccumulator("Opaque_ReducerJob_In")
  val reducerOutAcc = sc.longAccumulator("Opaque_ReducerJob_Out")
}

object OpaqueJobs {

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
    // SPARK_COMPRESSION: "false" (the default here) disables every Spark payload compressor.
    // See the block in the SparkConf below for why an oblivious protocol cannot leave them on.
    val sparkCompression: String = {
      val v = sys.props.getOrElse("SPARK_COMPRESSION", "false")
      if (v == null || v.trim.isEmpty) "false" else v.trim.toLowerCase
    }
    val sparkConf = new SparkConf()
      .setAppName(s"Opaque-Jobs-$tmpJobType-Workers-$numWorkers")
      .setMaster(s"local[$tmpSparkCores]")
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
    
    // return sparkContext
    sc
  }
  
  
  // ===============================================================================================
  // Main function with Loop Logic: InputFiles(ReducerJobs(NumWorkers(Repetitions)))
  // ===============================================================================================
  def main(args: Array[String]): Unit = {
    val dateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    println(Console.GREEN + s"\n>>> OPAQUE-SPARK-JOBS Started at: ${LocalDateTime.now().format(dateFormatter)}" + Console.RESET)
    println("=========================================================================")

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
    val numWorkersStr = sys.props.getOrElse("NUM_WORKERS", sys.props.getOrElse("NUM_REDUCERS", "3"))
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
          // Opaque has no weaver layer: numWorkers is s, the number of column sort partitions,
          // which is also the number of reducers.
          sys.props.put("NUM_REDUCERS", numWorkers.toString)
          sys.props.put("SPARK_CORES", numWorkers.toString)

          println(Console.MAGENTA + s"\n\n\n\n\n====================================================================================================================")
          println(s"   STARTING OPAQUE | FILE = $currentFileName | JOB = ${jobType.toLowerCase} | WORKERS = $numWorkers ")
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
          // N is a property of the input file, not of a repetition; kept for the median summary.
          var lastNGlobalTotal = 0
        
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
            lastNGlobalTotal = nGlobalTotal
            
            // Load base Opaque Config (will be dynamically reloaded for each InputFile, numWorkers and ReducerJob)
            val config = OpaqueConfig.load(isPrint = true)
            // PUBLIC wire width of every record column sort ships: the widest record, or a filler row.
            val recordWidth = math.max(recordsRDD.map(r => FixedLengthText.width(r._2)).max(),
                                       FixedLengthText.width(Array.fill(numFields)("DUMMY")))
            println(s"[Config] RECORD_WIDTH         : $recordWidth   (every record column sort ships is padded to this width)\n")
	    
            // If checkCorrectness is enabled, we collect the Int Keys to the Driver for further checkCorrectness.
            var inKeys: Array[Int] = null
            if (config.checkCorrectness) {
                inKeys = recordsRDD.map(_._1).collect()
            }
            
            // Quick Free Memory after loading data, before executing & recording OPAQUE Protocol
            println("          [JVM] Quick Free Memory after loading data.")
            forceGcAndCooldown(4000)
            // =================================
            
            
            // <<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<
            // <<<<< THE MASTER CLOCK STARTS: End-to-End Execution Started >>>>>
            val startTotalTime = System.nanoTime()
	    
            // Spark Accumulators to avoid attaching execution times to records
            val metrics = new OpaqueMetrics()
            
            // Instantiate Hardware Listener into current Spark Context
            val hwListener = new HardwareListener()
            sc.addSparkListener(hwListener)
            
            // Explicit type declaration before assigning
            var jobResultRDD: RDD[(Int, Array[String])] = null
            var finalCollectedData: Array[(Int, Array[String])] = Array.empty
            
            // ===============================================================================================
            // Step 1: Execute OPAQUE Protocol
            // ===============================================================================================
            println(s"\n[Step 1] Executing OPAQUE Protocol ...")
            
            // Note: finalReducerRDD_Raw contains Tuple: (ReducerID, (Key, RecordArray))
            // `layout` is the public column sort geometry (s, r, N).
            var (finalReducerRDD_Raw, layout) = OpaqueProtocol.runOpaque(recordsRDD, config, numFields, nGlobalTotal, metrics, recordWidth)
            // By extracting only the .values, we transform the structure to RDD[(Int, Array[String])]: (Key, RecordArray)
            var finalReducerRDD = finalReducerRDD_Raw.values
            
            // In industry, DO NOT persist an RDD unless it is strictly consumed by MULTIPLE downstream actions.
            // finalReducerRDD will be used in checkCorrectness, thus we persist it to prevent recomputations of Opaque Protocol.
            if (config.checkCorrectness || config.storeInCache) {
              println(s"      [Lazy Evaluation] STORE_IN_CACHE=${config.storeInCache}. Persisting result from OPAQUE Protocol 'finalReducerRDD' for further use.")
              // Replaced .cache() with serialized Memory & Disk persist if memory is not enough!
              // .cache() (MEMORY_ONLY) stores deserialized Tuples which inflate by 3x-4x in JVM, causing brutal GC eviction loops.
              // MEMORY_AND_DISK_SER compresses them into tightly packed byte arrays and safely spills to disk!
              finalReducerRDD.persist(StorageLevel.MEMORY_AND_DISK_SER)
            }
            
            
            // ===============================================================================================
            // Step 2: Execute Reducer-Side Jobs
            // ===============================================================================================
            println(s"\n[Step 2] Executing Reducer-Side Job: ${config.jobType} ...")
            
            val resTuple = OpaqueJobsFunctions.runReducerJob(
              config.jobType, finalReducerRDD, metrics, config.numReducers,
              nGlobalTotal, layout, numFields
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
            // We force Spark to execute all transformations above (OPAQUE Protocol + Reducer Job). 
            println(s"\n      [Lazy Evaluation] Triggering OPAQUE Protocol + Reducer Job ...")
            if (jobResultRDD != null) jobResultRDD.count()
            
            // <<<<< THE MASTER CLOCK STOPS: End-to-End Execution Finished >>>>>
            val totalWallClock = System.nanoTime() - startTotalTime
            // >>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>

            // Using Thread.sleep(2000) guarantees the asynchronous SparkListener threads have enough time to flush the final GC and Shuffle metrics
            Thread.sleep(2000)
            
            
            // ===============================================================================================
            // Step 3: CheckCorrectness & SaveResult
            // ===============================================================================================
            // --- Check Correctness for OPAQUE & REDUCER JOB ---
            if (config.checkCorrectness && inKeys != null) {
              // ============================
              // Check Correctness for OPAQUE
              println(s"\n[Check Correctness 1] Checking Opaque Column Sort Result ...")
              val startCheckCorrectnessSec1 = System.nanoTime()
              // We ONLY need Keys and isDummy for checking correctness.
              // Stripping out the massive Array[String] BEFORE collecting to driver
              val verificationRDD = finalReducerRDD.map(_._1)
              var finalPartitions = verificationRDD.glom().collect()
              
              OpaqueCheckCorrectness.checkColumnSort(finalPartitions, inKeys, layout)
              
              // Free temp check arrays
              for (rIdx <- 0 until config.numReducers) finalPartitions(rIdx) = null 
              finalPartitions = null
              println(f"      Finish in ${(System.nanoTime() - startCheckCorrectnessSec1)/1e9}%.4f s.")
              
              // ============================
              // Print Reducer Job Result
              println("\n[Print Result] Print Reducer Job Result ...")
              OpaquePrintResult.printJobResults(config.jobType, jobResultRDD, finalCollectedData)

              // ============================
              // Check Correctness for Reducer Job
              println(s"\n[Check Correctness 2] Checking Reducer Job Result ...")
              val startCheckCorrectnessSec2 = System.nanoTime()
              OpaqueJobsCheckCorrectness.runCheckCorrectness(config.jobType, jobResultRDD, finalCollectedData, inKeys)
              inKeys = null
              println(f"      Finish in ${(System.nanoTime() - startCheckCorrectnessSec2)/1e9}%.4f s.")
            }
            
            // --- Save Reducer Job Result to Disk ---
            if (config.saveResult) {
              println("\n[Save Result] Each Reducer Saving Reducer-Job Result Locally ...")
              val saveResultSec = System.nanoTime()
              OpaqueSaveResult.save(config, jobResultRDD, finalCollectedData, originalHeader, numFields)
              println(f"      Finish in ${(System.nanoTime() - saveResultSec)/1e9}%.4f s.")
            }
          
            
            // ===============================================================================================
            // Step 4: Performance Metrics Timing
            // ===============================================================================================
            // Calculate CPU Time
            def phase(name: String, totalAcc: Long, inAcc: Long, outAcc: Long, nodes: Double) =
              PhaseTime(name, inAcc / nodes / 1e9, (totalAcc - inAcc - outAcc) / nodes / 1e9, outAcc / nodes / 1e9)
            // COLUMNSORT's CPU column is the four intra-machine sorts; its in/out columns are the
            // five rounds of destination rebuild and routing-tuple construction.
            val r0 = config.numReducers.toDouble
            val phases = Seq(PhaseTime("COLSORT",
              metrics.shuffleInAcc.value / r0 / 1e9, metrics.sortTimeAcc.value / r0 / 1e9, metrics.shuffleOutAcc.value / r0 / 1e9))
            val reducerPhase = phase("REDUCER", metrics.reducerJobTimeAcc.value, metrics.reducerInAcc.value, metrics.reducerOutAcc.value, r0)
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
            OpaquePrintResult.printMetrics(repStr, phases, reducerPhase, totalSec,
                                           hwGCSec, hwReadMB, hwWriteMB, hwFetchSec, hwWriteTimeSec,
                                           hwMemSpillMB, hwDiskSpillMB, hwSerTimeSec)
            OpaqueSaveResult.saveMetricsCsv(config, currentFileName, repStr, layout,
                                            phases, reducerPhase, totalSec,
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
            // Destroys the entire SparkContext & BlockMan
            // Spark's Tungsten engine dynamically generates classes. The Thread ContextClassLoader 
            // keeps references to these massive Native Metaspace objects. We MUST reset it.
            Thread.currentThread().setContextClassLoader(ClassLoader.getSystemClassLoader)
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
          val dummyConfig = OpaqueConfig.load(isPrint = false)
          // The layout is a pure function of (N, s), so it is identical across the repetitions of
          // this cell and can be recomputed here for reporting.
          val medianLayout = COLUMNSORT.layoutFor(lastNGlobalTotal, dummyConfig.numReducers)
          OpaquePrintResult.printMedianMetrics(dummyConfig, measuredReps, medianPhases, medianReducerPhase, medianTotalWallClock, medHwGC, medHwRead, medHwWrite, medHwFetch, medHwWriteTime, medHwMemSpill, medHwDiskSpill, medHwSerTime)
          OpaqueSaveResult.saveMetricsCsv(dummyConfig, currentFileName, "Median", medianLayout, medianPhases, medianReducerPhase, medianTotalWallClock, medHwGC, medHwRead, medHwWrite, medHwFetch, medHwWriteTime, medHwMemSpill, medHwDiskSpill, medHwSerTime)
          
        } // End of outer numWorkers loop
      } // End of ReducerJobs loop
      println(Console.GREEN + s"\n>>> COMPLETED BENCHMARK FOR FILE = $currentFileName <<<" + Console.RESET)
    } // End of InputFiles list Loop
    println(Console.GREEN + s"\n>>> OPAQUE-SPARK-JOBS FINISHED SUCCESSFULLY." + Console.RESET)
  }
}
