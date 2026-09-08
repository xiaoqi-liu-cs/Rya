package Rya

import scala.io.Source
import java.io.{File, PrintWriter}

object DataLoader {
  // Ensure that commas within the body do not cause misalignment in the Key column during reading.
  def splitCsv(line: String): Array[String] = {
    // Replaced Scala ArrayBuffer with pure Java ArrayList to minimize object allocation GC overhead
    val result = new java.util.ArrayList[String]()
    // Replaced Scala StringBuilder with pure Java StringBuilder
    val cur = new java.lang.StringBuilder 
    var inQuotes = false
    var i = 0
    while (i < line.length) {
      val char = line(i)
      if (char == '\"') {
        if (inQuotes && i + 1 < line.length && line(i + 1) == '\"') {
          cur.append('\"'); i += 1 
        } else inQuotes = !inQuotes
      } else if (char == ',' && !inQuotes) {
        result.add(cur.toString()); cur.setLength(0)
      } else cur.append(char)
      i += 1
    }
    result.add(cur.toString())
    result.toArray(new Array[String](result.size())) // Fast Java collection conversion
  }

  // Safe CSV formatter to wrap fields containing commas or quotes in double quotes
  def formatCsvRow(fields: Array[String]): String = {
    fields.map { field =>
      if (field.contains(",") || field.contains("\"") || field.contains("\n")) {
        "\"" + field.replace("\"", "\"\"") + "\""
      } else {
        field
      }
    }.mkString(",")
  }

  // Extracts keys from CSV. The first row serves as the header for index mapping.
  def loadCsvData(fileName: String, keyColName: String): (Array[Int], Array[Int], Int, Array[String]) = {
    val file = new File(fileName)
    if (!file.exists()) {
      println(s"[DataLoader] Error: File '$fileName' not found.")
      return (Array.empty[Int], Array.empty[Int], 0, Array.empty[String])
    }
    val fileSource = Source.fromFile(file)
    val lines = fileSource.getLines()
    if (!lines.hasNext) { fileSource.close(); return (Array.empty[Int], Array.empty[Int], 0, Array.empty[String]) }
    
    // Get header
    val header = splitCsv(lines.next())
    val keyIndex = header.indexOf(keyColName)
    if (keyIndex == -1) {
      fileSource.close()
      throw new RuntimeException(s"Key column '$keyColName' not found!")
    }
    
    // Read line by line
    // Switched to Java ArrayList for primitive boxing optimization during I/O
    val keysBuffer = new java.util.ArrayList[Int]()
    while (lines.hasNext) {
      val line = lines.next()
      if (line.trim.nonEmpty) {
        val row = splitCsv(line)
        if (row.length > keyIndex) {
          // Attempt to safely parse the key. 
          // If your key column in real data is a String, you may need a String-to-Int hash mapping here in the future.
          try {
            keysBuffer.add(row(keyIndex).toInt)
          } catch {
            case _: NumberFormatException => 
              // Fallback if the extracted key isn't an integer. (Assuming your 'From' column was pre-processed into Ints)
              keysBuffer.add(row(keyIndex).hashCode)
          }
        }
      }
    }
    fileSource.close()
    
    // Convert and release the buffer for GC
    val inputDataInts = new Array[Int](keysBuffer.size())
    for (i <- 0 until keysBuffer.size()) inputDataInts(i) = keysBuffer.get(i)
    keysBuffer.clear()
    
    val globalKeys = inputDataInts.distinct.sorted
    (inputDataInts, globalKeys, globalKeys.length, header)
  }
  
  // ======================================================================================
  // OHIST
  // Save RYA Output: Weaver_0.csv -> Weaver_0_hist.csv
  def saveOutput(histogram: Array[(Int, Int)], inputFileName: String): Unit = {
    val baseName = if (inputFileName.contains(".")) inputFileName.substring(0, inputFileName.lastIndexOf('.')) else inputFileName
    val outputFile = new File(s"${baseName}_hist.csv")
    
    val writer = new PrintWriter(outputFile)
    try {
      // Add header
      writer.println("Key,Count")
      histogram.foreach { case (k, count) => writer.println(s"$k,$count") }
      println(Console.CYAN + s"\n[Output] Histogram saved to: ${outputFile.getAbsolutePath}" + Console.RESET)
    } finally { writer.close() }
  }
  
  // Get hist from csv
  def parseHistogramCSV(lines: Seq[String]): Map[Int, Int] = {
    lines.filter(_.trim.nonEmpty).drop(1).map { line =>
      val parts = line.split(",")
      (parts(0).trim.toInt, parts(1).trim.toInt)
    }.toMap
  }
  // ======================================================================================
  
  // ======================================================================================
  // OALLOC
  def saveToReducerInputs(
      partitions: Array[(Array[Int], Array[Boolean], Array[Array[String]])], 
      header: Array[String]
  ): Unit = {
    val dir = new File("Reducer_Inputs")
    if (!dir.exists()) dir.mkdir()
    
    val numCols = header.length
    
    partitions.zipWithIndex.foreach { case ((pKeys, pIsDummies, pRecords), i) =>
      val file = new File(s"Reducer_Inputs/Reducer_$i.csv")
      val writer = new PrintWriter(file)
      try {
        writer.println(formatCsvRow(header))
        
        for (j <- 0 until pKeys.length) {
          if (!pIsDummies(j)) {
             writer.println(formatCsvRow(pRecords(j)))
          } else {
             writer.println(Array.fill(numCols)("DUMMY").mkString(","))
          }
        }
      } finally {
        writer.close()
      }
    }
  }
  // ======================================================================================
}
