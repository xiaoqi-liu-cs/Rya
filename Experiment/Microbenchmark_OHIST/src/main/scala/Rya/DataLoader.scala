package Rya

import scala.io.Source
import java.io.{File, PrintWriter}
import scala.collection.mutable.ArrayBuffer

// Since the String mapping is strictly done in Step0_Client_Data_Process,
// this loader simply assumes the input is a purely numerical Int array.
object DataLoader {
  // Ensure that commas within the body do not cause misalignment in the Key column during reading.
  def splitCsv(line: String): Array[String] = {
    val result = ArrayBuffer[String]()
    val cur = new StringBuilder
    var inQuotes = false
    var i = 0
    while (i < line.length) {
      val char = line(i)
      if (char == '\"') {
        if (inQuotes && i + 1 < line.length && line(i + 1) == '\"') {
          cur.append('\"'); i += 1 
        } else inQuotes = !inQuotes
      } else if (char == ',' && !inQuotes) {
        result += cur.toString(); cur.setLength(0)
      } else cur.append(char)
      i += 1
    }
    result += cur.toString(); result.toArray
  }

  // Extract only the input column. Use this when the public key domain is supplied
  // independently and deriving distinct keys from private records would leak data.
  def loadCsvInputKeys(fileName: String, keyColName: String): Array[Int] = {
    val file = new File(fileName)
    if (!file.exists()) {
      println(s"[DataLoader] Error: File '$fileName' not found.")
      return Array.empty[Int]
    }
    val fileSource = Source.fromFile(file)
    val lines = fileSource.getLines()
    if (!lines.hasNext) { fileSource.close(); return Array.empty[Int] }
    
    // Get header
    val header = splitCsv(lines.next())
    val keyIndex = header.indexOf(keyColName)
    if (keyIndex == -1) {
      fileSource.close()
      throw new RuntimeException(s"Key column '$keyColName' not found!")
    }
    
    // Read line by line
    val keysBuffer = ArrayBuffer[Int]()
    while (lines.hasNext) {
      val line = lines.next()
      if (line.trim.nonEmpty) {
        val row = splitCsv(line)
        if (row.length > keyIndex) keysBuffer += row(keyIndex).toInt
      }
    }
    fileSource.close()
    
    val inputDataInts = keysBuffer.toArray
    inputDataInts
  }

  // This convenience method is retained for the existing benchmark arms that
  // intentionally derive the observed key set from the input.
  def loadCsvData(fileName: String, keyColName: String): (Array[Int], Array[Int], Int) = {
    val inputDataInts = loadCsvInputKeys(fileName, keyColName)
    val globalKeys = inputDataInts.distinct.sorted
    (inputDataInts, globalKeys, globalKeys.length)
  }
  
  // ======================================================================================
  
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
}
