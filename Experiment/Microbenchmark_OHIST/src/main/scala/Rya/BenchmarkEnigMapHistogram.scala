package Rya

import java.io.{File, FileWriter, PrintWriter}

/** Runs only the EnigMap histogram workload, independently of the OHIST suite. */
object BenchmarkEnigMapHistogram {
  private def setting(name: String, default: String): String =
    sys.props.getOrElse(name, sys.env.getOrElse(name, default))

  private def plaintextCounts(inputKeys: Array[Int], keyUniverse: Array[Int]): Array[Int] = {
    val counts = new Array[Int](keyUniverse.length)
    val base = keyUniverse(0)
    val contiguous = keyUniverse.indices.forall(i => keyUniverse(i).toLong == base.toLong + i.toLong)

    if (contiguous) {
      var i = 0
      while (i < inputKeys.length) {
        val index = inputKeys(i).toLong - base.toLong
        require(index >= 0 && index < counts.length,
          s"input key ${inputKeys(i)} is outside the supplied key universe")
        counts(index.toInt) += 1
        i += 1
      }
    } else {
      val indexByKey = new java.util.HashMap[Integer, Integer](keyUniverse.length * 4 / 3 + 1)
      var i = 0
      while (i < keyUniverse.length) {
        indexByKey.put(Integer.valueOf(keyUniverse(i)), Integer.valueOf(i))
        i += 1
      }
      i = 0
      while (i < inputKeys.length) {
        val index = indexByKey.get(Integer.valueOf(inputKeys(i)))
        require(index != null, s"input key ${inputKeys(i)} is outside the supplied key universe")
        counts(index.intValue()) += 1
        i += 1
      }
    }
    counts
  }

  private def matches(expected: Array[Int], actual: Array[(Int, Int)], keyUniverse: Array[Int]): Boolean = {
    if (expected.length != actual.length || actual.length != keyUniverse.length) return false
    var i = 0
    while (i < expected.length) {
      if (actual(i)._1 != keyUniverse(i) || actual(i)._2 != expected(i)) return false
      i += 1
    }
    true
  }

  private def medianRunIndex(times: Array[Double], firstMeasured: Int): Int = {
    val indices = (firstMeasured until times.length).toArray.sortBy(times(_))
    indices(indices.length / 2)
  }

  private def append(file: File, line: String): Unit = {
    val writer = new FileWriter(file, true)
    try writer.write(line + "\n") finally writer.close()
  }

  def main(args: Array[String]): Unit = {
    val inputDir = new File(setting(
      "INPUT_DIR",
      "/mnt/c/Users/lenovo/Desktop/VM_Shared_Data/New-Rya/Python_Generate_Data/data_benchmark"
    ))
    val fileNames = setting("ENIGMAP_HIST_FILES", "").split(",").map(_.trim).filter(_.nonEmpty)
    require(fileNames.nonEmpty, "ENIGMAP_HIST_FILES must list at least one CSV basename")

    val keyColumn = setting("KEY_COLUMN_NAME", "column0")
    val publicKeyCount = setting("ENIGMAP_HIST_KEY_COUNT", "0").toInt
    val publicKeyBase = setting("ENIGMAP_HIST_KEY_BASE", "0").toInt
    val repetitions = setting("REPETITIONS", "4").toInt
    val pageSize = setting("ENIGMAP_HIST_PAGE_SIZE", "8192").toInt
    val recordLimit = setting("BENCHMARK_RECORD_LIMIT", "0").toInt
    val checkCorrectness = setting("ENIGMAP_HIST_CHECK_CORRECTNESS", "true").toBoolean
    val executionMode = setting("EXEC_MODE", "native")
    val bitonicVersion = setting("BITONIC_VERSION", "padded").trim.toLowerCase
    require(repetitions >= 1, "REPETITIONS must be at least 1")
    require(pageSize > 0, "ENIGMAP_HIST_PAGE_SIZE must be positive")
    require(recordLimit >= 0, "BENCHMARK_RECORD_LIMIT must be zero or positive")
    require(publicKeyCount >= 0, "ENIGMAP_HIST_KEY_COUNT must be zero or positive")
    require(bitonicVersion == "recursive" || bitonicVersion == "padded",
      "BITONIC_VERSION must be recursive or padded")
    // EnigMap_OSORT reads the selected implementation at each OBIN sort call.
    sys.props.put("BITONIC_VERSION", bitonicVersion)

    val warmupRepetitions = if (repetitions >= 2) 1 else 0
    val measuredRepetitions = repetitions - warmupRepetitions
    val resultDir = new File("result_plot")
    require(resultDir.exists() || resultDir.mkdirs(), s"cannot create ${resultDir.getAbsolutePath}")
    val csvFile = new File(resultDir, s"benchmark_EnigMap_HIST_${bitonicVersion}.csv")
    val logFile = new File(resultDir, s"benchmark_EnigMap_HIST_${bitonicVersion}_log.txt")
    val csvHeader = "Mode,ExecutionMode,FileName,Records,Keys,Repetition,Total,InputPreparation,EnigMapConstruction,EnigMapInitialize,RecordUpdates,HistogramReadback,CheckCorrectness,BitonicVersion"
    val csvWriter = new PrintWriter(csvFile)
    try csvWriter.println(csvHeader) finally csvWriter.close()
    val logWriter = new PrintWriter(logFile)
    try logWriter.println("EnigMap histogram benchmark") finally logWriter.close()

    println("====================================================================")
    println("          EnigMap Histogram Only Benchmark")
    println(s"Input directory: ${inputDir.getAbsolutePath}")
    println(s"Files: ${fileNames.mkString(", ")}")
    println(s"Execution mode: $executionMode")
    println(s"EnigMap bitonic version: $bitonicVersion")
    println(s"Repetitions: $repetitions ($warmupRepetitions warm-up + $measuredRepetitions measured)")
    println(s"Correctness check: $checkCorrectness")
    if (checkCorrectness && executionMode.equalsIgnoreCase("sgx")) {
      println("[Security note] The plaintext correctness oracle uses key-dependent memory accesses. This is a validation run, not a strong-obliviousness trace.")
    }
    println("====================================================================")

    fileNames.foreach { fileName =>
      val inputFile = new File(inputDir, fileName)
      require(inputFile.isFile, s"input file not found: ${inputFile.getAbsolutePath}")
      println(s"\nLoading $fileName ...")
      val allInputKeys = DataLoader.loadCsvInputKeys(inputFile.getAbsolutePath, keyColumn)
      require(allInputKeys.nonEmpty, s"no input records found in ${inputFile.getAbsolutePath}")
      val keyUniverse = if (publicKeyCount > 0) {
        val lastKey = publicKeyBase.toLong + publicKeyCount.toLong - 1L
        require(lastKey <= Int.MaxValue && lastKey >= Int.MinValue,
          "ENIGMAP_HIST_KEY_BASE + ENIGMAP_HIST_KEY_COUNT exceeds the Int key range")
        Array.tabulate(publicKeyCount)(i => (publicKeyBase.toLong + i.toLong).toInt)
      } else {
        allInputKeys.distinct.sorted
      }
      require(keyUniverse.nonEmpty, s"empty key universe in ${inputFile.getAbsolutePath}")

      val inputKeys = if (recordLimit > 0) allInputKeys.take(math.min(recordLimit, allInputKeys.length)) else allInputKeys
      val expected = if (checkCorrectness) plaintextCounts(inputKeys, keyUniverse) else null
      val recordCount = inputKeys.length
      val keyCount = keyUniverse.length
      println(s"Records: $recordCount, keys: $keyCount, page size: $pageSize")
      if (publicKeyCount == 0)
        println("[Security note] Key universe was derived from input records; set ENIGMAP_HIST_KEY_COUNT and ENIGMAP_HIST_KEY_BASE to use a public dense domain.")

      val totalTimes = new Array[Double](repetitions)
      val preparationTimes = new Array[Double](repetitions)
      val constructionTimes = new Array[Double](repetitions)
      val initializationTimes = new Array[Double](repetitions)
      val updateTimes = new Array[Double](repetitions)
      val readbackTimes = new Array[Double](repetitions)

      var repetition = 0
      while (repetition < repetitions) {
        val metrics = new EnigMapHistogramMetrics()
        val start = System.nanoTime()
        val histogram = EnigMapHistogram.run(inputKeys, keyUniverse, pageSize, metrics)
        totalTimes(repetition) = (System.nanoTime() - start) / 1e9
        preparationTimes(repetition) = metrics.inputPreparationNs / 1e9
        constructionTimes(repetition) = metrics.mapConstructionNs / 1e9
        initializationTimes(repetition) = metrics.initializationNs / 1e9
        updateTimes(repetition) = metrics.updateNs / 1e9
        readbackTimes(repetition) = metrics.readbackNs / 1e9

        if (checkCorrectness) {
          require(matches(expected, histogram, keyUniverse),
            s"EnigMap histogram correctness failed for $fileName at repetition ${repetition + 1}")
          println(s"[PASS] Correctness: $recordCount records, $keyCount keys, repetition ${repetition + 1}")
        }

        val repetitionLabel = if (repetition < warmupRepetitions) s"${repetition + 1}(warmup)" else (repetition + 1).toString
        val csvRow = s"EnigMap-HIST,$executionMode,$fileName,$recordCount,$keyCount,$repetitionLabel,${totalTimes(repetition)},${preparationTimes(repetition)},${constructionTimes(repetition)},${initializationTimes(repetition)},${updateTimes(repetition)},${readbackTimes(repetition)},$checkCorrectness,$bitonicVersion"
        append(csvFile, csvRow)
        println(f"Run ${repetition + 1}%d/$repetitions%d${if (repetition < warmupRepetitions) " [WARM-UP]" else ""}: total=${totalTimes(repetition)}%.6f s, prepare=${preparationTimes(repetition)}%.6f s, construct=${constructionTimes(repetition)}%.6f s, initialize=${initializationTimes(repetition)}%.6f s, updates=${updateTimes(repetition)}%.6f s, readback=${readbackTimes(repetition)}%.6f s")
        repetition += 1
        if (repetition < repetitions) System.gc()
      }

      val median = medianRunIndex(totalTimes, warmupRepetitions)
      val medianRow = s"EnigMap-HIST,$executionMode,$fileName,$recordCount,$keyCount,Median,${totalTimes(median)},${preparationTimes(median)},${constructionTimes(median)},${initializationTimes(median)},${updateTimes(median)},${readbackTimes(median)},$checkCorrectness,$bitonicVersion"
      append(csvFile, medianRow)
      append(logFile, s"File: $fileName | Execution mode: $executionMode | Bitonic version: $bitonicVersion | Records: $recordCount | Keys: $keyCount | Page size: $pageSize | Correctness: $checkCorrectness | Runs: $repetitions ($warmupRepetitions warm-up + $measuredRepetitions measured)")
      append(logFile, f"Median run total: ${totalTimes(median)}%.6f s | input preparation: ${preparationTimes(median)}%.6f s | map construction: ${constructionTimes(median)}%.6f s | EnigMap initialize: ${initializationTimes(median)}%.6f s | updates: ${updateTimes(median)}%.6f s | readback: ${readbackTimes(median)}%.6f s")
      println(f"Median of $measuredRepetitions%d measured runs: ${totalTimes(median)}%.6f s")
      System.gc()
    }

    println(s"\nResults: ${csvFile.getPath}")
    println(s"Log: ${logFile.getPath}")
  }
}
