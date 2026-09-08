package Rya

import org.apache.spark.rdd.RDD
import org.apache.spark.TaskContext
import java.io.File

object SaveResult {

  // ===============================================================================================
  // Save execution times and metrics to CSV
  // ===============================================================================================
  def saveMetricsCsv(config: RyaConfig, currentFileName: String, repStr: String, 
                     ohistCpu: Double, oallocCpu: Double, ryaCpu: Double, 
                     reducerCpu: Double, totalWallClock: Double,
                     jvmGCTime: Double, shuffleReadMB: Double, shuffleWriteMB: Double,
                     fetchWaitTime: Double, writeTime: Double,
                     memSpillMB: Double, diskSpillMB: Double, serTimeSec: Double): Unit = {
                     
    val csvFile = new File("./result_plot/result.csv")
    val needsHeader = !csvFile.exists()
    val fwCsv = new java.io.FileWriter(csvFile, true)
    
    // Write header including Alpha and Repetition
    if (needsHeader) {
      fwCsv.write("Baseline,OSORT_ALGO,InputFile,ReducerJob,NumWorkers,Alpha,Repetition,OHIST_CPU(s),OALLOC_CPU(s),RYA_CPU(s),REDUCER_CPU(s),TOTAL_TIME(s),JVM_GC_TIME(s),SHUFFLE_READ_WAIT(s),SHUFFLE_WRITE_DISK(s),SHUFFLE_READ(MB),SHUFFLE_WRITE(MB),MEM_SPILL(MB),DISK_SPILL(MB),SERIALIZATION(s)\n")
    }
    
    // Write the data row
    fwCsv.write(s"Rya,${config.osortAlgo},$currentFileName,${config.jobType},${config.numWeavers},${config.alpha},$repStr,$ohistCpu,$oallocCpu,$ryaCpu,$reducerCpu,$totalWallClock,$jvmGCTime,$fetchWaitTime,$writeTime,$shuffleReadMB,$shuffleWriteMB,$memSpillMB,$diskSpillMB,$serTimeSec\n")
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
      case "globalsort" | "" | "none" => saveRecords(jobResultRDD, originalHeader, numFields)
      case "median" => saveMedian(finalCollectedData, originalHeader)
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
          if (recordTuple._1 != Int.MaxValue) { // if !isDummy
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
  // Save Median, writing to single Master file
  // ===============================================================================================
  private def saveMedian(data: Array[(Int, Array[String])], header: Array[String]): Unit = {
    if (data.nonEmpty) {
      val outputFile = new File("./Reducer_Results/median.csv")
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
    rdd.foreachPartition { iter =>
      if (iter.hasNext) {
        val currentReducerId = TaskContext.get().partitionId()
        val outputFile = new File(s"./Reducer_Results/InvIdx_Reducer_$currentReducerId.csv")
        val bw = new java.io.BufferedWriter(new java.io.FileWriter(outputFile))
        
        // Exact 2 columns for header
        val headerArr = Array("WordKey", "DocID")
        bw.write(DataLoader.formatCsvRow(headerArr) + "\n")
        
        while(iter.hasNext) {
          val r = iter.next()
          if (r._1 != Int.MaxValue) { // If Real
             bw.write(s"${r._1},${DataLoader.formatCsvRow(r._2)}\n")
          } else {     
             // Exact 2 columns for dummy to strictly align and avoid ",,,,,,"
             val dummyRowStr = Array("DUMMY", "DUMMY").mkString(",")
             bw.write(dummyRowStr + "\n")
          }
        }
        bw.close()
      }
    }
    println(Console.GREEN + s"      [✓] Saved Distributed InvertedIndex to ./Reducer_Results/InvIdx_Reducer_i.csv" + Console.RESET)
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
}
