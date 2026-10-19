package SortAlignVsSODASparkClusters

import java.io.{File, FileWriter}

object SaveResult {

  // ===============================================================================================
  // ./result_plot/result_spark.csv, one row per run, the same columns for every method:
  //   Method,OSORT_IMPL,HIST_END,InputFile,NumWorkers,NumKeys,Repetition,
  //   LOCAL_IN/CPU/OUT(s)    stage 1 (every node, before any communication)
  //   STAGE2_IN/CPU/OUT(s)   SODA's stage 2 (every node, after the exchange); 0 for Sort+Align
  //   GLOBAL_IN/CPU/OUT(s)   stage 3, the global combine (tasks + the trusted driver); 0 for HIST_END=local
  //   CPU_TOTAL(s)           sum of the CPU columns (mean per node)
  //   TOTAL_TIME(s)          wall clock (E2E)
  //   E2E_MINUS_CPU(s)       TOTAL_TIME - CPU_TOTAL: communication + Spark
  //   CPU_SLOWEST_NODE(s)    CPU of the slowest node per stage, plus the driver
  //   NATIVE_TOTAL(s)        SODA, HIST_END=global: until every node holds R_j
  //   SHUFFLE_READ/WRITE(MB), RESULT_TO_DRIVER(MB), SHUFFLE_READ_WAIT(s), SHUFFLE_WRITE_DISK(s),
  //   JVM_GC_TIME(s), MEM_SPILL(MB), DISK_SPILL(MB), SERIALIZATION(s),
  //   EXCHANGE_RECORDS, OUTPUT_RECORDS (SODA), ROWS_CPU (every row's CPU, "name=sec;...")
  // ===============================================================================================
  def saveMetricsCsv(config: CompareConfig, currentFileName: String, repStr: String, r: RunResult): Unit = {
    val dir = new File("./result_plot")
    if (!dir.exists()) dir.mkdirs()
    val csvFile = new File(dir, "result_spark_clusters.csv")   // [CLUSTER]
    val needsHeader = !csvFile.exists()
    val fw = new FileWriter(csvFile, true)
    if (needsHeader)
      fw.write("Method,OSORT_IMPL,HIST_END,InputFile,NumWorkers,NumKeys,Repetition," +
               "LOCAL_IN(s),LOCAL_CPU(s),LOCAL_OUT(s),STAGE2_IN(s),STAGE2_CPU(s),STAGE2_OUT(s),GLOBAL_IN(s),GLOBAL_CPU(s),GLOBAL_OUT(s)," +
               "CPU_TOTAL(s),TOTAL_TIME(s),E2E_MINUS_CPU(s),CPU_SLOWEST_NODE(s),NATIVE_TOTAL(s)," +
               "SHUFFLE_READ(MB),SHUFFLE_WRITE(MB),RESULT_TO_DRIVER(MB),SHUFFLE_READ_WAIT(s),SHUFFLE_WRITE_DISK(s)," +
               "JVM_GC_TIME(s),MEM_SPILL(MB),DISK_SPILL(MB),SERIALIZATION(s),EXCHANGE_RECORDS,OUTPUT_RECORDS,ROWS_CPU\n")
    def st(s: Int) = s"${r.stageSum(s, _.in)},${r.stageSum(s, _.cpu)},${r.stageSum(s, _.out)}"
    val rowsCpu = r.rows.map(p => f"${p.name}=${p.cpu}%.6f").mkString(";")
    fw.write(s"${r.method},${r.osortImpl},${r.histEnd},$currentFileName,${r.numWorkers},${r.numKeys},$repStr," +
             s"${st(1)},${st(2)},${st(3)}," +
             s"${r.cpuTotal},${r.totalSec},${r.commSpark},${r.criticalCpu},${r.nativeSec}," +
             s"${r.hw.readMB},${r.hw.writeMB},${r.hw.resultMB},${r.hw.fetchWait},${r.hw.writeTime}," +
             s"${r.hw.gc},${r.hw.memSpillMB},${r.hw.diskSpillMB},${r.hw.serTime},${r.exchangeRecords},${r.outputRecords},$rowsCpu\n")
    fw.close()
  }
}
