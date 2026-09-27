package Weave

// Spark dependencies
import org.apache.spark.rdd.RDD
import org.apache.spark.TaskContext
import java.io.File

object WeaveSaveResult {

  // ===============================================================================================
  // Save execution times and metrics to CSV
  // ===============================================================================================
  // Columns: every phase contributes IN / CPU / OUT / TOTAL, in that order, so a spreadsheet can
  // compare the CPU columns of the four baselines directly. NOTE: the header changed when the
  // breakdown was introduced - delete an old ./result_plot/result.csv before the first new run,
  // otherwise the rows will not line up with the header already in the file.
  def saveMetricsCsv(config: WeaveConfig, currentFileName: String, repStr: String,
                     phases: Seq[PhaseTime], reducer: PhaseTime, totalWallClock: Double,
                     jvmGCTime: Double, shuffleReadMB: Double, shuffleWriteMB: Double,
                     fetchWaitTime: Double, writeTime: Double,
                     memSpillMB: Double, diskSpillMB: Double, serTimeSec: Double): Unit = {

    val csvFile = new File("./result_plot/result.csv")
    val needsHeader = !csvFile.exists() || csvFile.length() == 0L
    val fwCsv = new java.io.FileWriter(csvFile, true)

    val all = phases :+ reducer
    if (needsHeader) {
      val phaseCols = all.map(p => s"${p.name}_IN(s),${p.name}_CPU(s),${p.name}_OUT(s),${p.name}_TOTAL(s)").mkString(",")
      fwCsv.write("Baseline,SortMode,InputFile,ReducerJob,NumWorkers,Param,Repetition," + phaseCols +
                  ",PROTOCOL_CPU(s),ALL_PHASE_CPU(s),TOTAL_TIME(s),JVM_GC_TIME(s),SHUFFLE_READ_WAIT(s),SHUFFLE_WRITE_DISK(s),SHUFFLE_READ(MB),SHUFFLE_WRITE(MB),MEM_SPILL(MB),DISK_SPILL(MB),SERIALIZATION(s)\n")
    }

    val phaseVals = all.map(p => s"${p.in},${p.cpu},${p.out},${p.total}").mkString(",")
    val protocolCpu = phases.map(_.cpu).sum
    val allCpu = protocolCpu + reducer.cpu
    fwCsv.write(s"Weave,-,$currentFileName,${config.jobType},${config.numWeavers},${config.alpha},$repStr," +
                s"$phaseVals,$protocolCpu,$allCpu,$totalWallClock,$jvmGCTime,$fetchWaitTime,$writeTime,$shuffleReadMB,$shuffleWriteMB,$memSpillMB,$diskSpillMB,$serTimeSec\n")
    fwCsv.close()
  }

  // ===============================================================================================
  // Dispatcher to dynamically call the correct Save function
  // ===============================================================================================
  def save(
      config: WeaveConfig,
      jobResultRDD: RDD[(Int, Array[String])], 
      finalCollectedData: Array[(Int, Array[String])],
      originalHeader: Array[String],
      numFields: Int
  ): Unit = {
    
    // Clear old results
    val outputDir = new File("./Reducer_Results/")
    if (!outputDir.exists()) outputDir.mkdirs()
    else {
      val files = outputDir.listFiles()
      if (files != null) files.foreach(_.delete())
    }

    config.jobType.toLowerCase match {
      // BETA = 1: the histogram was taken from the HIST phase. Otherwise assemble it on the master from the
      // reducers' RDD, the same flow as savePerKeyMedian.
      case "histogram" =>
        if (finalCollectedData.nonEmpty) saveHistogram(finalCollectedData)
        else saveHistogram(NonObliviousJobsFunctions.mergeHistogram(jobResultRDD.filter(_._1 != Int.MaxValue).collect()))
      case "globalsort" | "" | "none" => saveRecords(jobResultRDD, originalHeader, numFields)
      case "median" | "perkeymedian" => savePerKeyMedian(jobResultRDD, originalHeader)
      case "globalmedian" => saveGlobalMedian(finalCollectedData, originalHeader)
      case "invertedindex" => saveInvertedIndex(jobResultRDD, numFields)
      case "pagerank" => savePageRank(jobResultRDD, numFields)
      case _ => println(Console.YELLOW + s"      [!] No save method implemented for ${config.jobType}." + Console.RESET)
    }
  }

  // ===============================================================================================
  // Save Records for general cases, each reducer writing its own result
  // ===============================================================================================
  private def saveRecords(rdd: RDD[(Int, Array[String])], header: Array[String], numFields: Int): Unit = {
    rdd.foreachPartition { iter =>
      if (iter.hasNext) {
        val currentReducerId = TaskContext.get().partitionId()
        val outputFile = new File(s"./Reducer_Results/Reducer_$currentReducerId.csv")
        val bw = new java.io.BufferedWriter(new java.io.FileWriter(outputFile))
        
        bw.write(DataLoader.formatCsvRow(header) + "\n")
        val dummyRowStr = Array.fill(numFields)("DUMMY").mkString(",") + "\n"
        
        while(iter.hasNext) {
          val recordTuple = iter.next()
          if(recordTuple._1 != Int.MaxValue) { // if !isDummy
            bw.write(DataLoader.formatCsvRow(recordTuple._2) + "\n")
          } else {
            bw.write(dummyRowStr)
          }
        }
        bw.close()
      }
    }
    println(Console.GREEN + s"      [✓] Saved Distributed Records (Sort/Raw) to ./Reducer_Results/Reducer_i.csv" + Console.RESET)
  }

  // ===============================================================================================
  // Save Histogram, writing to single Master file
  // ===============================================================================================
  private def saveHistogram(data: Array[(Int, Array[String])]): Unit = {
    if (data.nonEmpty) {
      val outputFile = new File("./Reducer_Results/histogram.csv")
      val bw = new java.io.BufferedWriter(new java.io.FileWriter(outputFile))
      
      bw.write("Word,Count\n")
      for (r <- data) {
        bw.write(s"${r._2(0)},${r._2(1)}\n")
      }
      bw.close()
      println(Console.GREEN + s"      [✓] Saved Global Histogram to ${outputFile.getPath}" + Console.RESET)
    }
  }
  // ===============================================================================================
  // MASTER-SIDE ASSEMBLY - Per-Key Median
  //
  // Every reducer emitted exactly n_r slots so that its output volume carries no information about
  // how many distinct keys it holds. Of those slots, the real ones each carry the median record of
  // one group. The master is the first place where the dummies may be dropped, because dropping
  // them here reveals only the size of the FINAL RESULT (the number of distinct keys in the whole
  // dataset), which is the output size and is released to the client anyway.
  // ===============================================================================================
  private def savePerKeyMedian(rdd: RDD[(Int, Array[String])], header: Array[String]): Unit = {
    if (rdd == null) return
    val medians = rdd.filter(_._1 != Int.MaxValue).collect().sortBy(_._1)
    if (medians.isEmpty) return
    val outputFile = new File("./Reducer_Results/median_perkey.csv")
    val bw = new java.io.BufferedWriter(new java.io.FileWriter(outputFile))
    bw.write(DataLoader.formatCsvRow(header) + "\n")
    medians.foreach { case (_, rec) => bw.write(DataLoader.formatCsvRow(rec) + "\n") }
    bw.close()
    println(Console.GREEN + s"      [OK] Saved ${medians.length} per-key medians to ${outputFile.getPath}" + Console.RESET)
  }
  // ===============================================================================================
  // MASTER-SIDE ASSEMBLY - Global Median
  //
  // The reducers each sent one fixed-width slot; the driver already read the median out of the
  // target slot inside the job, so there is a single pair to write here.
  // ===============================================================================================
  private def saveGlobalMedian(finalCollectedData: Array[(Int, Array[String])], header: Array[String]): Unit = {
    if (finalCollectedData == null || finalCollectedData.isEmpty) return
    val outputFile = new File("./Reducer_Results/median_global.csv")
    val bw = new java.io.BufferedWriter(new java.io.FileWriter(outputFile))
    bw.write(DataLoader.formatCsvRow(header) + "\n")
    finalCollectedData.foreach { case (_, rec) => bw.write(DataLoader.formatCsvRow(rec) + "\n") }
    bw.close()
    println(Console.GREEN + s"      [OK] Saved the global median to ${outputFile.getPath}" + Console.RESET)
  }
  // ===============================================================================================
  // MASTER-SIDE ASSEMBLY - Inverted Index (per key)
  //
  // The reducers deliver the FLAT stream of <Word, DocID> pairs, already grouped by word: a word's
  // postings are one contiguous run. Assembling a posting list is therefore a cut, not a
  // concatenation - the master walks the stream once and starts a new list wherever the word
  // changes. This is the only place a variable-length list is materialised, and it happens in the
  // trusted coordinator, so no data-dependent allocation ever occurs inside a reducer enclave.
  // ===============================================================================================
  private def saveInvertedIndex(rdd: RDD[(Int, Array[String])], numFields: Int): Unit = {
    if (rdd == null) return
    // collect() preserves partition order and, within a partition, emission order - which is the
    // sorted-by-word order the reducers produced.
    val stream = rdd.filter(_._1 != Int.MaxValue).collect()
    val lists = scala.collection.mutable.LinkedHashMap.empty[Int, scala.collection.mutable.ArrayBuffer[String]]
    for ((word, rec) <- stream)
      lists.getOrElseUpdate(word, scala.collection.mutable.ArrayBuffer.empty[String]) += (if (rec.length > 0) rec(0) else "")
    val outputFile = new File("./Reducer_Results/invertedindex.csv")
    val bw = new java.io.BufferedWriter(new java.io.FileWriter(outputFile))
    bw.write("Word,PostingList\n")
    for (word <- lists.keys.toArray.sorted)
      bw.write(DataLoader.formatCsvRow(Array(word.toString, lists(word).mkString(" "))) + "\n")
    bw.close()
    println(Console.GREEN + s"      [OK] Assembled ${lists.size} posting lists from ${stream.length} postings -> ${outputFile.getPath}" + Console.RESET)
  }




  // ===============================================================================================
  // Save PageRank
  // Runs distributively and pads Dummies to disk to maintain Volume Obliviousness!
  // ===============================================================================================
  private def savePageRank(rdd: RDD[(Int, Array[String])], numFields: Int): Unit = {
    rdd.foreachPartition { iter =>
      if (iter.hasNext) {
        val currentReducerId = TaskContext.get().partitionId()
        val outputFile = new File(s"./Reducer_Results/PR_Reducer_$currentReducerId.csv")
        val bw = new java.io.BufferedWriter(new java.io.FileWriter(outputFile))
        
        val headerArr = Array.fill(numFields)("")
        headerArr(0) = "NodeID"; headerArr(1) = "PageRankValue"
        bw.write(DataLoader.formatCsvRow(headerArr) + "\n")
        
        while(iter.hasNext) {
          val r = iter.next()
          if (r._1 != Int.MaxValue) {
             bw.write(DataLoader.formatCsvRow(r._2) + "\n")
          } else {
             val dummyRowStr = Array.fill(numFields)("DUMMY").mkString(",")
             bw.write(dummyRowStr + "\n")
          }
        }
        bw.close()
      }
    }
    println(Console.GREEN + s"      [✓] Saved Distributed PageRank to ./Reducer_Results/PR_Reducer_i.csv" + Console.RESET)
  }

  // Keep the original per-worker CSV format for existing plots and real-record counts.
  // CPU(s) is compute elapsed time, not an OS thread-CPU clock.
  def savePerWorkerCsv(config: WeaveConfig, currentFileName: String, repStr: String,
                       phases: Seq[PhaseTimePerWorker], reducer: PhaseTimePerWorker,
                       numWorkers: Int, realsPerWorker: Array[Int] = null): Unit = {
    val csvFile = new File("./result_plot/result_per_worker.csv")
    val needsHeader = !csvFile.exists() || csvFile.length() == 0L
    val fwCsv = new java.io.FileWriter(csvFile, true)

    try {
      if (needsHeader) {
        fwCsv.write("Baseline,SortMode,InputFile,ReducerJob,NumWorkers,Alpha,Repetition," +
                    "Phase,Worker,IN(s),CPU(s),OUT(s),TOTAL(s),CPU_SPREAD_MAXOVERMIN,REALS_OWNED\n")
      }
      def reals(w: Int): Int =
        if (realsPerWorker != null && w >= 0 && w < realsPerWorker.length) realsPerWorker(w) else -1

      val prefix = s"Weave,-,$currentFileName,${config.jobType}," +
                   s"${config.numWeavers},${config.alpha},$repStr"
      for (p <- phases :+ reducer) {
        val spread = p.cpuSpread
        var w = 0
        while (w < numWorkers) {
          fwCsv.write(s"$prefix,${p.name},$w,${p.in(w)},${p.cpu(w)},${p.out(w)},${p.total(w)},$spread,${reals(w)}\n")
          w += 1
        }
        val d = p.numSlots - 1
        if (p.total(d) != 0.0) {
          fwCsv.write(s"$prefix,${p.name},driver,${p.in(d)},${p.cpu(d)},${p.out(d)},${p.total(d)},$spread,-1\n")
        }
      }
    } finally fwCsv.close()
    println(Console.GREEN + s"      [OK] Per-worker timing appended to ${csvFile.getPath}" + Console.RESET)
  }

  /** Runtime diagnostics stay in a separate CSV so the original header remains valid. */
  def saveWorkerRuntimeCsv(config: WeaveConfig, currentFileName: String, repStr: String,
                           phases: Seq[PhaseTimePerWorker], runtimes: Seq[PhaseRuntimeTiming],
                           numWorkers: Int): Unit = {
    require(phases.length == runtimes.length)
    val csvFile = new File("./result_plot/result_per_worker_runtime.csv")
    val needsHeader = !csvFile.exists() || csvFile.length() == 0L
    val gcAvailable = WorkerRuntimeTiming.jvmGcMs() >= 0L
    val fwCsv = new java.io.FileWriter(csvFile, true)
    println("\n[1c] PER-WORKER RUNTIME DIAGNOSTICS (GC window is this worker JVM's collection time)")
    println("    PHASE/WORKER       COMPUTE_WALL    THREAD_CPU    NONCPU    GC_WINDOW")
    var missingThreadCpu = false
    try {
      if (needsHeader) fwCsv.write(
        "Baseline,InputFile,ReducerJob,NumWorkers,Alpha,Repetition,Phase,Worker," +
        "IN_WALL(s),COMPUTE_WALL(s),OUT_WALL(s),TOTAL_WALL(s)," +
        "THREAD_CPU_COMPUTE(s),NONCPU_COMPUTE(s),JVM_GC_WINDOW(s)\n")
      for ((phase, runtime) <- phases.zip(runtimes)) {
        val threadCpu = runtime.computeThreadCpuSeconds
        val gc = runtime.jvmGcWindowPw.seconds
        val observed = runtime.observedPw.value
        for (w <- 0 until numWorkers) {
          val cpuValid = observed(w) > 0L && !threadCpu(w).isNaN
          if (!cpuValid && phase.cpu(w) > 0.0) missingThreadCpu = true
          val cpuText = if (cpuValid) threadCpu(w).toString else ""
          val nonCpuText = if (cpuValid) math.max(0.0, phase.cpu(w) - threadCpu(w)).toString else ""
          val gcText = if (gcAvailable && observed(w) > 0L) gc(w).toString else ""
          fwCsv.write(s"Weave,$currentFileName,${config.jobType},${config.numWeavers},${config.alpha}," +
                      s"$repStr,${phase.name},$w,${phase.in(w)},${phase.cpu(w)},${phase.out(w)}," +
                      s"${phase.total(w)},$cpuText,$nonCpuText,$gcText\n")
          val label = s"${phase.name}/w$w"
          val threadShown = if (cpuValid) f"${threadCpu(w)}%.4f" else "NA"
          val nonCpuShown = if (cpuValid) f"${math.max(0.0, phase.cpu(w) - threadCpu(w))}%.4f" else "NA"
          val gcShown = if (gcText.nonEmpty) f"${gc(w)}%.4f" else "NA"
          println(f"    $label%-17s ${phase.cpu(w)}%10.4f s  $threadShown%10s s  $nonCpuShown%8s s  $gcShown%9s s")
        }
      }
    } finally fwCsv.close()
    if (missingThreadCpu)
      println(Console.YELLOW + "    [Timing] Task thread CPU clock unavailable or stalled; THREAD_CPU and NONCPU are NA for affected workers." + Console.RESET)
    println(Console.GREEN + s"      [OK] Worker runtime diagnostics appended to ${csvFile.getPath}" + Console.RESET)
  }
}
