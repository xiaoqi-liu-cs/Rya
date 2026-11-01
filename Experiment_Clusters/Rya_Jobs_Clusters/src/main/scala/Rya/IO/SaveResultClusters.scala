package Rya

import org.apache.spark.rdd.RDD
import org.apache.spark.TaskContext
import java.io.File

object SaveResultClusters {

  // ===============================================================================================
  // Save execution times and metrics to CSV
  // ===============================================================================================
  // Columns: every phase contributes IN / CPU / OUT / TOTAL, in that order, so that a spreadsheet
  // can compare the CPU columns of the four baselines directly. NOTE: the header changed when the
  // breakdown was introduced - delete an old ./result_plot/result.csv before the first new run,
  // otherwise the rows will not line up with the header already in the file. The same holds since
  // OHIST_METHOD and NUM_UNIQUE_KEYS (the k the histogram was built with) follow OSORT_ALGO.
  def saveMetricsCsv(config: RyaConfig, currentFileName: String, repStr: String,
                     phases: Seq[PhaseTime], reducer: PhaseTime, totalWallClock: Double,
                     jvmGCTime: Double, shuffleReadMB: Double, shuffleWriteMB: Double,
                     fetchWaitTime: Double, writeTime: Double,
                     memSpillMB: Double, diskSpillMB: Double, serTimeSec: Double): Unit = {

    val csvFile = new File("./result_plot/result.csv")
    val needsHeader = !csvFile.exists()
    val fwCsv = new java.io.FileWriter(csvFile, true)

    // Set by RyaJobs for the current input file: the k OHIST / Sort+Align built the histogram with.
    val numUniqueKeys = sys.props.getOrElse("CURRENT_NUM_UNIQUE_KEYS", "")
    val all = phases :+ reducer
    if (needsHeader) {
      val phaseCols = all.map(p => s"${p.name}_IN(s),${p.name}_CPU(s),${p.name}_OUT(s),${p.name}_TOTAL(s)").mkString(",")
      // BITONIC_VERSION after OSORT_ALGO, OALLOC_SECURITY,LAMBDA after BITONIC_VERSION (LAMBDA is empty with
      // OALLOC_SECURITY=off), SAMPLING,HIST_PADDING,BETA,GLOBAL_SEED after NUM_UNIQUE_KEYS - archive an older
      // result.csv first.
      fwCsv.write("Baseline,OSORT_ALGO,BITONIC_VERSION,OALLOC_SECURITY,LAMBDA,OHIST_METHOD,SAMPLING_METHOD,NUM_UNIQUE_KEYS,SAMPLING,HIST_PADDING,BETA,GLOBAL_SEED,InputFile,ReducerJob,NumWorkers,Alpha,Repetition," + phaseCols +
                  ",PROTOCOL_CPU(s),ALL_PHASE_CPU(s),TOTAL_TIME(s),JVM_GC_TIME(s),SHUFFLE_READ_WAIT(s),SHUFFLE_WRITE_DISK(s),SHUFFLE_READ(MB),SHUFFLE_WRITE(MB),MEM_SPILL(MB),DISK_SPILL(MB),SERIALIZATION(s)\n")
    }

    val phaseVals = all.map(p => s"${p.in},${p.cpu},${p.out},${p.total}").mkString(",")
    val protocolCpu = phases.map(_.cpu).sum
    val allCpu = protocolCpu + reducer.cpu
    // The effective BITONIC_VERSION / SAMPLING / HIST_PADDING / BETA / GLOBAL_SEED of this run.
    // Only the method the run used is recorded: a sampled run has SAMPLING_METHOD and an empty OHIST_METHOD,
    // every other run (SAMPLING=false, and the histogram job) OHIST_METHOD and an empty SAMPLING_METHOD.
    val ohistMethod = if (config.sampling) "" else config.ohistMethod
    val samplingMethod = if (config.sampling) config.samplingMethod else ""
    fwCsv.write(s"Rya,${config.osortAlgo},${config.bitonicVersion},${OALLOC.security},${OALLOC.lambdaLabel},$ohistMethod,$samplingMethod,$numUniqueKeys,${config.sampling},${config.histPadding},${config.beta},${config.globalSeed},$currentFileName,${config.jobType},${config.numWeavers},${config.alpha},$repStr," +
                s"$phaseVals,$protocolCpu,$allCpu,$totalWallClock,$jvmGCTime,$fetchWaitTime,$writeTime,$shuffleReadMB,$shuffleWriteMB,$memSpillMB,$diskSpillMB,$serTimeSec\n")
    fwCsv.close()
  }

  // ===============================================================================================
  // Dispatcher to dynamically call the correct Save function
  // ===============================================================================================
  def save(
      config: RyaConfig,
      jobResultRDD: RDD[(Int, Array[String])], 
      finalCollectedData: Array[(Int, Array[String])],
      originalHeader: Array[String],
      numFields: Int
  ): Unit = {
    if (!config.saveResult) return

    println("\n[Step 4.5] Reducer Local Save Executing...")
    
    // Clear old results
    val outputDir = new File("./Reducer_Results/")
    if (!outputDir.exists()) outputDir.mkdirs()
    else {
      val files = outputDir.listFiles()
      if (files != null) files.foreach(_.delete())
    }

    config.jobType.toLowerCase match {
      case "histogram" => saveHistogram(finalCollectedData)
      case RyaConfig.HISTOGRAM_K_N => saveHistogramKn(jobResultRDD)
      case "globalsort" | "" | "none" => saveRecords(jobResultRDD, originalHeader, numFields)
      case "median" | "perkeymedian" => savePerKeyMedian(jobResultRDD, originalHeader)
      case "globalmedian" => saveGlobalMedian(finalCollectedData, originalHeader)
      case "invertedindex" => saveInvertedIndex(jobResultRDD, numFields)
      case "pagerank" => savePageRank(jobResultRDD, numFields)
      case _ => println(Console.YELLOW + s"      [!] No save method implemented for ${config.jobType}." + Console.RESET)
    }
  }

  // ===============================================================================================
  // Where a reducer writes its own file. That code runs inside an executor, whose working directory
  // is a per-application directory under $SPARK_HOME/work on its worker node, so "./Reducer_Results"
  // does not exist there. Cross-node it is a fixed directory on every node under /opt/rya, which the
  // executor enclave mounts; locally it stays ./Reducer_Results next to the driver's files.
  // ===============================================================================================
  private def reducerOutputDir(rdd: RDD[_]): String =
    if (rdd.sparkContext.isLocal) "./Reducer_Results" else "/opt/rya/results/Reducer_Results"

  // ===============================================================================================
  // Save Records for general cases, each reducer writing its own result
  // ===============================================================================================
  private def saveRecords(rdd: RDD[(Int, Array[String])], header: Array[String], numFields: Int): Unit = {
    val outDir = reducerOutputDir(rdd)
    rdd.foreachPartition { iter =>
      if (iter.hasNext) {
        val currentReducerId = TaskContext.get().partitionId()
        new File(outDir).mkdirs()
        val outputFile = new File(s"$outDir/Reducer_$currentReducerId.csv")
        val bw = new java.io.BufferedWriter(new java.io.FileWriter(outputFile))
        
        bw.write(DataLoader.formatCsvRow(header) + "\n")
        val dummyRowStr = Array.fill(numFields)("DUMMY").mkString(",") + "\n"
        
        while(iter.hasNext) {
          val recordTuple = iter.next()
          if (recordTuple._1 != Int.MaxValue) { // if !isDummy
            bw.write(DataLoader.formatCsvRow(recordTuple._2) + "\n")
          } else {
            bw.write(dummyRowStr)
          }
        }
        bw.close()
      }
    }
    println(Console.GREEN + s"      [✓] Saved Distributed Records (Sort/Raw) to $outDir/Reducer_i.csv on each reducer's node" + Console.RESET)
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
  // Histogram-k=n: the reducers' real rows, merged on the master in key order, written as the histogram
  // job writes its result (Reducer_Results/histogram.csv), so the two outputs can be compared directly.
  // ===============================================================================================
  private def saveHistogramKn(rdd: RDD[(Int, Array[String])]): Unit =
    saveHistogram(rdd.filter(_._1 != Int.MaxValue).collect().sortBy(_._1))

  // ===============================================================================================
  // Per-Key Median: one row per distinct key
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
  // The driver already read the median out of the target reducer inside the job, so there is a
  // single pair to write here.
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
  // Inverted Index (per key)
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
    val outDir = reducerOutputDir(rdd)
    rdd.foreachPartition { iter =>
      if (iter.hasNext) {
        val currentReducerId = TaskContext.get().partitionId()
        new File(outDir).mkdirs()
        val outputFile = new File(s"$outDir/PR_Reducer_$currentReducerId.csv")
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
    println(Console.GREEN + s"      [✓] Saved Distributed PageRank to $outDir/PR_Reducer_i.csv on each reducer's node" + Console.RESET)
  }
}
