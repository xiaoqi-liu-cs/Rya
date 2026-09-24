package NativeSpark

import scala.io.Source
import java.io.{File, PrintWriter}
// Codec and CodingErrorAction for robust text parsing
import scala.io.Codec
import java.nio.charset.CodingErrorAction

object DataLoader {
  
  // Accept a reusable StringBuilder to eliminate millions of GC allocations
  // Ensure that commas within the body do not cause misalignment in the Key column during reading.
  def splitCsv(line: String, reusableSb: java.lang.StringBuilder): Array[String] = {
    // Replaced Scala ArrayBuffer with pure Java ArrayList to minimize object allocation GC overhead
    val result = new java.util.ArrayList[String]()
    
    // Reset the shared buffer instead of allocating a new one
    reusableSb.setLength(0) 
    
    var inQuotes = false
    var i = 0
    while (i < line.length) {
      val char = line(i)
      if (char == '\"') {
        if (inQuotes && i + 1 < line.length && line(i + 1) == '\"') {
          reusableSb.append('\"'); i += 1 
        } else inQuotes = !inQuotes
      } else if (char == ',' && !inQuotes) {
        result.add(reusableSb.toString()); reusableSb.setLength(0)
      } else reusableSb.append(char)
      i += 1
    }
    result.add(reusableSb.toString())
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
    
    // Create a robust Codec that replaces malformed bytes instead of crashing JVM
    implicit val codec: Codec = Codec("UTF-8")
    codec.onMalformedInput(CodingErrorAction.REPLACE)
    codec.onUnmappableCharacter(CodingErrorAction.REPLACE)
    
    // Pass the resilient codec into the file reader
    val fileSource = Source.fromFile(file)(codec)
    val lines = fileSource.getLines()
    if (!lines.hasNext) { fileSource.close(); return (Array.empty[Int], Array.empty[Int], 0, Array.empty[String]) }
    
    // Instantiate a single StringBuilder to reuse across all rows
    val reusableSb = new java.lang.StringBuilder(1024)
    
    // Get header
    val header = splitCsv(lines.next(), reusableSb)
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
        val row = splitCsv(line, reusableSb)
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
    
    // ----------------------------------------------------------------
    // Formatted console output for total records and distinct keys
    val totalRecords = inputDataInts.length
    val totalDistinctKeys = globalKeys.length
    println(Console.CYAN + s"      [DataLoader] Input File          : $fileName" + Console.RESET)
    println(Console.CYAN + f"      [DataLoader] Total Records       : $totalRecords%,d" + Console.RESET)
    println(Console.CYAN + f"      [DataLoader] Target Key Column   : '$keyColName'" + Console.RESET)
    println(Console.CYAN + f"      [DataLoader] Total Distinct Keys : $totalDistinctKeys%,d" + Console.RESET)
    // ----------------------------------------------------------------
    
    (inputDataInts, globalKeys, globalKeys.length, header)
  }


  // -----------------------------------------------------------------------------------------
  // ONE-PASS DATA LOADER
  // -----------------------------------------------------------------------------------------
  def loadAllDataSoA(fileName: String, keyColName: String): (Array[Int], Array[Array[String]], Array[Int], Int, Array[String]) = {
    val file = new File(fileName)
    if (!file.exists()) {
      println(s"[DataLoader] Error: File '$fileName' not found.")
      return (Array.empty[Int], Array.empty[Array[String]], Array.empty[Int], 0, Array.empty[String])
    }
    
    // Create a robust Codec that replaces malformed bytes instead of crashing JVM
    implicit val codec: Codec = Codec("UTF-8")
    codec.onMalformedInput(CodingErrorAction.REPLACE)
    codec.onUnmappableCharacter(CodingErrorAction.REPLACE)

    val fileSource = Source.fromFile(file)(codec)
    val lines = fileSource.getLines()
    if (!lines.hasNext) { fileSource.close(); return (Array.empty[Int], Array.empty[Array[String]], Array.empty[Int], 0, Array.empty[String]) }
    
    // Instantiate a single StringBuilder to reuse across all rows
    val reusableSb = new java.lang.StringBuilder(1024)
    
    // Get header
    val header = splitCsv(lines.next(), reusableSb)
    val keyIndex = header.indexOf(keyColName)
    if (keyIndex == -1) {
      fileSource.close()
      throw new RuntimeException(s"Key column '$keyColName' not found!")
    }
    
    // Read line by line in a single pass
    // Use two parallel ArrayLists to build Structure of Arrays (SoA)
    val keysBuffer = new java.util.ArrayList[Int]()
    val recordsBuffer = new java.util.ArrayList[Array[String]]()
    
    while (lines.hasNext) {
      val line = lines.next()
      if (line.trim.nonEmpty) {
        val row = splitCsv(line, reusableSb)
        var key = -1
        if (row.length > keyIndex) {
          try {
            key = row(keyIndex).toInt
          } catch {
            case _: NumberFormatException => 
              key = row(keyIndex).hashCode
          }
        }
        keysBuffer.add(key)
        recordsBuffer.add(row)
      }
    }
    fileSource.close()
    
    // Convert buffers to Arrays and release the buffers for GC
    val inKeys = new Array[Int](keysBuffer.size())
    val inRecords = new Array[Array[String]](recordsBuffer.size())
    for (i <- 0 until keysBuffer.size()) {
        inKeys(i) = keysBuffer.get(i)
        inRecords(i) = recordsBuffer.get(i)
    }
    
    keysBuffer.clear()
    recordsBuffer.clear()
    
    val globalKeys = inKeys.distinct.sorted
    
    // ----------------------------------------------------------------
    // Formatted console output for total records and distinct keys
    val totalRecords = inKeys.length
    val totalDistinctKeys = globalKeys.length
    println(s"      [DataLoader] Input File          : $fileName")
    println(f"      [DataLoader] Total Records       : $totalRecords%,d")
    println(f"      [DataLoader] Target Key Column   : '$keyColName'")
    println(f"      [DataLoader] Total Distinct Keys : $totalDistinctKeys%,d")
    // ----------------------------------------------------------------
    
    (inKeys, inRecords, globalKeys, globalKeys.length, header)
  }
}
