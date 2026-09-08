package ClientDataProcess

import scala.io.Source
import java.io.{File, PrintWriter, BufferedWriter, FileWriter}
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import scala.collection.mutable

object Main {
  // Regex-based CSV split to handle commas inside quotes (e.g., Body text)
  def splitCsv(line: String): Array[String] = {
    val result = mutable.ArrayBuffer[String]()
    val cur = new StringBuilder
    var inQuotes = false
    var i = 0
    while (i < line.length) {
      val char = line(i)
      if (char == '\"') {
        // If two consecutive quotation marks are encountered within a pair of quotation marks, 
        // they indicate an escaped quotation mark; retain only one.
        if (inQuotes && i + 1 < line.length && line(i + 1) == '\"') {
          cur.append('\"')
          i += 1
        } else {
          inQuotes = !inQuotes
        }
      } else if (char == ',' && !inQuotes) {
        result += cur.toString()
        cur.setLength(0)
      } else {
        cur.append(char)
      }
      i += 1
    }
    result += cur.toString()
    result.toArray
  }
  
  // Prevents commas within the body content from disrupting the column count during serialization.
  def toCsvRow(row: Array[String]): String = {
    row.map { field =>
      // If a field contains commas, double quotes, or line breaks, 
      // it must be enclosed in double quotes, and any internal double quotes must be escaped by doubling them.
      if (field.contains(",") || field.contains("\"") || field.contains("\n")) {
        "\"" + field.replace("\"", "\"\"") + "\""
      } else {
        field
      }
    }.mkString(",")
  }
  
  // Fixes a misalignment bug caused by the incorrect 
  // truncation of fields containing line breaks (such as Enron emails).
  def readNextLogicalRecord(iterator: Iterator[String]): Option[String] = {
    if (!iterator.hasNext) return None
    val builder = new StringBuilder()
    var inQuotes = false

    while (iterator.hasNext) {
      val line = iterator.next()
      builder.append(line)

      // Count the number of quotation marks in this line to update the status.
      var i = 0
      while (i < line.length) {
        if (line(i) == '"') inQuotes = !inQuotes
        i += 1
      }

      if (!inQuotes) {
        // The closing quotation mark indicates that this is a complete logical line.
        return Some(builder.toString())
      } else {
        // The quotation mark is unclosed, indicating a newline within the string; 
        // restore the newline character and continue reading.
        builder.append("\n") 
      }
    }
    // The final piece of data at the end of the file.
    if (builder.nonEmpty) Some(builder.toString()) else None
  }

  def main(args: Array[String]): Unit = {
    println("\n==========================================================")
    println("   Step 0: RYA Client-Side Data Processor                ")
    println("==========================================================")

    // =================================================================================================
    // 1. Start of time recording
    val startTime = System.nanoTime()
    
    // =================================================================================================
    // 1.1 Initialization
    val mode = sys.props.getOrElse("MODE", "PRE").toUpperCase
    val inputFileName = sys.props.getOrElse("INPUT_FILE", "Example.csv")
    val keyColumnName = sys.props.getOrElse("KEY_COLUMN_NAME", "column0")
    val mappingFileName = sys.props.getOrElse("MAPPING_FILE", "Example_Rya_Mapping.csv")
    
    val inputFile = new File(inputFileName)
    if (!inputFile.exists()) {
      println(s"Error: Input file '$inputFileName' not found.")
      return
    }

    println(s"Reading raw string data from $inputFileName ...")
    
    val lineIterator = Source.fromFile(inputFile).getLines()
    if (!lineIterator.hasNext) return

    val headerRecordOpt = readNextLogicalRecord(lineIterator)
    if (headerRecordOpt.isEmpty) return
    val header = splitCsv(headerRecordOpt.get)
    val keyIndex = header.indexOf(keyColumnName)

    if (keyIndex == -1) {
      println(s"Error: Key column '$keyColumnName' not found in header.")
      return
    }

    // =================================================================================================
    // 2. Run PRE or AFTER mode
    // --------------------------------------------------------------------------
    // MODE 1 - PreProcess (String Keys -> Integer Keys)
    // --------------------------------------------------------------------------
    if (mode == "PRE") {
      println(s"[Status] Mode: PRE (PreProcess). Target Key: $keyColumnName")
      
      // Output names
      val inputOutputName = inputFileName.stripSuffix(".csv") + "_Rya_Input.csv"
      val mappingOutputName = inputFileName.stripSuffix(".csv") + "_Rya_Mapping.csv"

      // For write data
      val inputWriter = new BufferedWriter(new FileWriter(inputOutputName))
      val mappingWriter = new PrintWriter(new BufferedWriter(new FileWriter(mappingOutputName)))

      var nextId = 0
      val keyMap = mutable.Map[String, Int]()

      try {
        // 1. write the head of _Rya_Input.csv and  _Rya_Mapping.csv
        inputWriter.write(toCsvRow(header) + "\n")
        mappingWriter.println("DenseID,OriginalKey")

        var recordCount = 0
        var currentRecordOpt = readNextLogicalRecord(lineIterator)
        
        // Iteratively read logical lines to completely resolve column misalignment.
        while (currentRecordOpt.isDefined) {
          val line = currentRecordOpt.get
          if (line.trim.nonEmpty) {
            val r = splitCsv(line)
            if (r.length > keyIndex) {
              val originalKey = r(keyIndex)
              
              val denseId = keyMap.getOrElseUpdate(originalKey, {
                val id = nextId
                mappingWriter.println(toCsvRow(Array(id.toString, originalKey)))
                nextId += 1
                id
              })
              
              inputWriter.write(toCsvRow(r.updated(keyIndex, denseId.toString)) + "\n")
              
              recordCount += 1
              if (recordCount % 10000 == 0) {
                System.out.print(f"\r>>> Processed $recordCount%,d records... Unique Keys: $nextId")
              }
            }
          }
          currentRecordOpt = readNextLogicalRecord(lineIterator)
        }
        println(s"\n[Success] PreProcess Complete!")
        println(s" - Total Records: $recordCount")
        println(s" - Unique Keys: $nextId")
        println(s" - Output 1: $inputOutputName")
        println(s" - Output 2: $mappingOutputName")
      } finally {
        inputWriter.close()
        mappingWriter.close()
      }
    }
    
    // =================================================================================================
    // --------------------------------------------------------------------------
    // MODE 2 - AfterProcess (Integer Keys -> String Keys)
    // --------------------------------------------------------------------------
    else if (mode == "AFTER") {
      println(s"[Status] Mode: AFTER (AfterProcess). Restoring keys...")
      
      if (mappingFileName.isEmpty || !new File(mappingFileName).exists()) {
        println(s"Error: Mapping file '$mappingFileName' required for AFTER mode.")
        return
      }

      // loading _Rya_Mapping.csv
      val reverseMap = mutable.Map[String, String]()
      val mapSource = Source.fromFile(mappingFileName)
      try {
        val mapIterator = mapSource.getLines()
        if (mapIterator.hasNext) mapIterator.next()
        
        var mapRecordOpt = readNextLogicalRecord(mapIterator)
        while (mapRecordOpt.isDefined) {
          val line = mapRecordOpt.get
          if (line.trim.nonEmpty) {
            val parts = splitCsv(line)
            if (parts.length >= 2) {
              reverseMap += (parts(0) -> parts(1))
            }
          }
          mapRecordOpt = readNextLogicalRecord(mapIterator)
        }
      } finally { mapSource.close() }
      println(s"[Status] Mapping table loaded. Total entries in $mappingFileName: ${reverseMap.size}")

      val finalOutputName = inputFileName.stripSuffix(".csv") + "_Final.csv"
      val finalWriter = new BufferedWriter(new FileWriter(finalOutputName))
      
      var unknownKeyCount = 0
      try {
        finalWriter.write(toCsvRow(header) + "\n")
        
        var recordCount = 0
        var currentRecordOpt = readNextLogicalRecord(lineIterator)
        
        while (currentRecordOpt.isDefined) {
          val line = currentRecordOpt.get
          if (line.trim.nonEmpty) {
            val r = splitCsv(line)
            if (r.length > keyIndex) {
              val integerKey = r(keyIndex)
              
              val originalKeyOpt = reverseMap.get(integerKey)
              val originalKey = if (originalKeyOpt.isDefined) {
                originalKeyOpt.get
              } else {
                unknownKeyCount += 1
                "UNKNOWN_KEY"
              }

              finalWriter.write(toCsvRow(r.updated(keyIndex, originalKey)) + "\n")
              recordCount += 1
              if (recordCount % 10000 == 0) {
                System.out.print(f"\r>>> Restoring $recordCount%,d records... ")
                System.out.flush()
              }
            }
          }
          currentRecordOpt = readNextLogicalRecord(lineIterator)
        }
        
        println(s"\n----------------------------------------------------------")
        println(s"             AFTER PROCESS FINAL STATISTICS               ")
        println(s"----------------------------------------------------------")
        println(s"Total Records Processed : $recordCount")
        
        if (unknownKeyCount > 0) {
          println(Console.RED + f"WARNING: Found $unknownKeyCount%,d UNKNOWN_KEYS!" + Console.RESET)
          println(Console.RED + "This indicates that the Mapping file may not match the input data." + Console.RESET)
        } else {
          println(Console.GREEN + "SUCCESS: All keys were successfully restored. (0 UNKNOWN_KEYS)" + Console.RESET)
        }
        println(s"----------------------------------------------------------")
        println(s"[Success] Final Output: $finalOutputName")
      } finally {
        finalWriter.close()
      }
    }
    
    // =================================================================================================
 
    // 3. End of time recording
    val endTime = System.nanoTime()
    val durationMs = (endTime - startTime) / 1e6
    val durationSec = durationMs / 1000.0
    println(Console.GREEN + f"\n>>> Total Execution Time: $durationMs%.2f ms ($durationSec%.4f s)" + Console.RESET)
  }
}
