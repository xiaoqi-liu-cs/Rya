package Opaque

// Spark dependencies
import org.apache.spark.rdd.RDD
import org.apache.spark.TaskContext
import java.io.File

object OpaqueSaveResultClusters {

  // ===============================================================================================
  // Save execution times and metrics to CSV
  // ===============================================================================================
  // Columns: every phase contributes IN / CPU / OUT / TOTAL, in that order, so a spreadsheet can
  // compare the CPU columns of the four baselines directly. NOTE: the header changed when the
  // breakdown was introduced - archive older CSVs with a different header before a new run.
  // Main sets RESULT_CSV_PATH for the combined experiment; standalone runs keep result.csv.
  def saveMetricsCsv(config: OpaqueConfig, currentFileName: String, repStr: String,
                     layout: COLUMNSORT.Layout,
                     phases: Seq[PhaseTime], reducer: PhaseTime, totalWallClock: Double,
                     jvmGCTime: Double, shuffleReadMB: Double, shuffleWriteMB: Double,
                     fetchWaitTime: Double, writeTime: Double,
                     memSpillMB: Double, diskSpillMB: Double, serTimeSec: Double): Unit = {

    val csvFile = new File(sys.props.getOrElse("RESULT_CSV_PATH", "./result_plot/result.csv"))
    val needsHeader = !csvFile.exists()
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
    fwCsv.write(s"Opaque,${INTRASORT.modeLabel},$currentFileName,${config.jobType},${config.numReducers},${layout.r},$repStr," +
                s"$phaseVals,$protocolCpu,$allCpu,$totalWallClock,$jvmGCTime,$fetchWaitTime,$writeTime,$shuffleReadMB,$shuffleWriteMB,$memSpillMB,$diskSpillMB,$serTimeSec\n")
    fwCsv.close()
  }

  // ===============================================================================================
  // Dispatcher to dynamically call the correct Save function
  // ===============================================================================================
  def save(
      config: OpaqueConfig,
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
      // Opaque's HistogramCount comes out of the distributed OAGG operator, so its result is an
      // RDD of (key, count) rows padded with dummies, not a driver-side array as in Rya.
      // Master-side assembly from the reducers' RDD, the same flow as saveGlobalMedian.
      case "histogram" => saveHistogram(OpaqueJobsFunctions.mergeHistogram(jobResultRDD.filter(_._1 != Int.MaxValue).collect()))
      case "globalsort" | "" | "none" => saveRecords(jobResultRDD, originalHeader, numFields)
      case "globalmedian" => saveGlobalMedian(finalCollectedData, originalHeader)
      case "invertedindex" => saveInvertedIndex(jobResultRDD, numFields)
      case "pagerank" => savePageRank(jobResultRDD, numFields)
      case _ => println(Console.YELLOW + s"      [!] No save method implemented for ${config.jobType}." + Console.RESET)
    }
  }

  // ===============================================================================================
  // Save Records for general cases, each reducer writing its own result
  // ===============================================================================================
  // Where a reducer writes its own file. That code runs inside an executor, whose working directory
  // is a per-application directory under $SPARK_HOME/work on its worker node, so "./Reducer_Results"
  // does not exist there. Cross-node it is a fixed directory on every node under /opt/rya, which the
  // executor enclave mounts; locally it stays ./Reducer_Results next to the driver's files.
  // ===============================================================================================
  private def reducerOutputDir(rdd: RDD[_]): String =
    if (rdd.sparkContext.isLocal) "./Reducer_Results" else "/opt/rya/results/Reducer_Results"

  // ===============================================================================================
  private def saveRecords(rdd: RDD[(Int, Array[String])], header: Array[String], numFields: Int): Unit = {
    val outDir = reducerOutputDir(rdd)
    rdd.foreachPartition { iter =>
      if (iter.hasNext) {
        val currentReducerId = TaskContext.get().partitionId()
        val outputFile = { new File(outDir).mkdirs(); new File(s"$outDir/Reducer_$currentReducerId.csv") }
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
    println(Console.GREEN + s"      [✓] Saved Distributed Records (Sort/Raw) to $outDir/Reducer_i.csv on each reducer\'s node" + Console.RESET)
  }

  // ===============================================================================================
  // Save the Histogram produced by the distributed oblivious aggregation. Each reducer writes its
  // own file, and dummy rows are written out too, so the on-disk volume stays data-independent -
  // exactly what saveRecords and saveInvertedIndex already do for the other jobs.
  // ===============================================================================================
  private def saveHistogramRDD(rdd: RDD[(Int, Array[String])]): Unit = {
    if (rdd == null) return
    val outDir = reducerOutputDir(rdd)
    rdd.foreachPartition { iter =>
      if (iter.hasNext) {
        val currentReducerId = TaskContext.get().partitionId()
        val outputFile = { new File(outDir).mkdirs(); new File(s"$outDir/Histogram_Reducer_$currentReducerId.csv") }
        val bw = new java.io.BufferedWriter(new java.io.FileWriter(outputFile))
        bw.write("Word,Count\n")
        while (iter.hasNext) {
          val r = iter.next()
          if (r._1 != Int.MaxValue) bw.write(s"${r._2(0)},${r._2(1)}\n")
          else bw.write("DUMMY,-1\n")
        }
        bw.close()
      }
    }
    println(Console.GREEN + s"      [OK] Saved Distributed Histogram to $outDir/Histogram_Reducer_i.csv on each reducer\'s node" + Console.RESET)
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
  // Save Global Median, writing to single Master file
  // ===============================================================================================
  private def saveGlobalMedian(data: Array[(Int, Array[String])], header: Array[String]): Unit = {
    if (data.nonEmpty) {
      val outputFile = new File("./Reducer_Results/median_global.csv")
      val bw = new java.io.BufferedWriter(new java.io.FileWriter(outputFile))
      bw.write(DataLoader.formatCsvRow(header) + "\n")
      bw.write(DataLoader.formatCsvRow(data(0)._2) + "\n")
      bw.close()
      println(Console.GREEN + s"      [✓] Saved Global Median to ${outputFile.getPath}" + Console.RESET)
    }
  }

  // ===============================================================================================
  // Save Inverted Index, each reducer writing its own result
  // Writes Dummy rows to maintain Volume Pattern Obliviousness on Disk
  // ===============================================================================================
  // Utilizes DataLoader.formatCsvRow to securely quote commas inside docIDs!
  private def saveInvertedIndex(rdd: RDD[(Int, Array[String])], numFields: Int): Unit = {
    val outDir = reducerOutputDir(rdd)
    rdd.foreachPartition { iter =>
      if (iter.hasNext) {
        val currentReducerId = TaskContext.get().partitionId()
        val outputFile = { new File(outDir).mkdirs(); new File(s"$outDir/InvIdx_Reducer_$currentReducerId.csv") }
        val bw = new java.io.BufferedWriter(new java.io.FileWriter(outputFile))
        
        // Exact 2 columns for header
        val headerArr = Array("Word", "DocIDs")
        bw.write(DataLoader.formatCsvRow(headerArr) + "\n")
        
        while(iter.hasNext) {
          val r = iter.next()
          if (r._1 != Int.MaxValue) { // If Real
             bw.write(DataLoader.formatCsvRow(r._2) + "\n")
          } else {     
             // Exact 2 columns for dummy to strictly align and avoid ",,,,,,"
             val dummyRowStr = Array("DUMMY", "DUMMY").mkString(",")
             bw.write(dummyRowStr + "\n")
          }
        }
        bw.close()
      }
    }
    println(Console.GREEN + s"      [✓] Saved Distributed InvertedIndex to $outDir/InvIdx_Reducer_i.csv on each reducer\'s node" + Console.RESET)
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
        val outputFile = { new File(outDir).mkdirs(); new File(s"$outDir/PR_Reducer_$currentReducerId.csv") }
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
    println(Console.GREEN + s"      [✓] Saved Distributed PageRank to $outDir/PR_Reducer_i.csv on each reducer\'s node" + Console.RESET)
  }
}
