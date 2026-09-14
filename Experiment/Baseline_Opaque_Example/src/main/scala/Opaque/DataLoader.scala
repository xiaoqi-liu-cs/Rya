package Opaque

import scala.io.Source
import java.io.{File, PrintWriter}
import scala.collection.mutable.ArrayBuffer

// Since the String mapping is strictly done in Step0_Client_Data_Process,
// this loader simply assumes the key column is a purely numerical Int.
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
        if (inQuotes && i + 1 < line.length && line(i + 1) == '\"') { cur.append('\"'); i += 1 }
        else inQuotes = !inQuotes
      } else if (char == ',' && !inQuotes) {
        result += cur.toString(); cur.setLength(0)
      } else cur.append(char)
      i += 1
    }
    result += cur.toString(); result.toArray
  }

  /** Returns (keys, full records, distinct sorted keys, numFields). */
  def loadCsvData(fileName: String, keyColName: String): (Array[Int], Array[Array[String]], Array[Int], Int) = {
    val file = new File(fileName)
    if (!file.exists()) {
      println(Console.RED + s"[DataLoader] Error: File '$fileName' not found." + Console.RESET)
      return (Array.empty[Int], Array.empty[Array[String]], Array.empty[Int], 0)
    }
    val fileSource = Source.fromFile(file)
    val lines = fileSource.getLines()
    if (!lines.hasNext) { fileSource.close(); return (Array.empty[Int], Array.empty[Array[String]], Array.empty[Int], 0) }

    val header = splitCsv(lines.next())
    val keyIndex = header.indexOf(keyColName)
    if (keyIndex == -1) {
      fileSource.close()
      throw new RuntimeException(s"Key column '$keyColName' not found!")
    }

    val keysBuffer = ArrayBuffer[Int]()
    val recsBuffer = ArrayBuffer[Array[String]]()
    while (lines.hasNext) {
      val line = lines.next()
      if (line.trim.nonEmpty) {
        val row = splitCsv(line)
        if (row.length > keyIndex) { keysBuffer += row(keyIndex).toInt; recsBuffer += row }
      }
    }
    fileSource.close()

    val keys = keysBuffer.toArray
    (keys, recsBuffer.toArray, keys.distinct.sorted, header.length)
  }

  /** Save the column-sorted output, one file per reducer, dummies included. */
  def saveColumns(cols: Array[COLUMNSORT.Column], inputFileName: String): Unit = {
    val base = if (inputFileName.contains(".")) inputFileName.substring(0, inputFileName.lastIndexOf('.')) else inputFileName
    val dir = new File("Reducer_Inputs")
    if (!dir.exists()) dir.mkdirs()
    for (j <- cols.indices) {
      val out = new File(dir, s"Reducer_$j.csv")
      val w = new PrintWriter(out)
      try {
        w.println("key,isDummy,record")
        val (meta, pay) = cols(j)
        for (i <- meta.indices) {
          val k = (meta(i) >> 32).toInt
          val isDummy = k == COLUMNSORT.DUMMY_KEY
          val keyStr = if (isDummy) "DUMMY" else k.toString
          val recStr = pay(i).mkString("|")
          w.println(keyStr + "," + isDummy + "," + recStr)
        }
      } finally w.close()
    }
    println(Console.CYAN + s"\n[Output] Column sort output saved to ./Reducer_Inputs/Reducer_i.csv (base: $base)" + Console.RESET)
  }

  /** Save the aggregation result. */
  def saveHistogram(result: Array[Array[(Int, Int)]], inputFileName: String): Unit = {
    val base = if (inputFileName.contains(".")) inputFileName.substring(0, inputFileName.lastIndexOf('.')) else inputFileName
    val out = new File(s"${base}_hist.csv")
    val w = new PrintWriter(out)
    try {
      w.println("Key,Count")
      for (p <- result; (k, c) <- p if k != COLUMNSORT.DUMMY_KEY) w.println(s"$k,$c")
    } finally w.close()
    println(Console.CYAN + s"[Output] Histogram saved to: ${out.getAbsolutePath}" + Console.RESET)
  }
}
