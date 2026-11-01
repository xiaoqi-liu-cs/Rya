name := "Histogram_Creation"
version := "0.1.0"
scalaVersion := "2.12.17"

Compile / mainClass := Some("Rya.Main")

// --- Configuration ---

// Enable forking to pass Java options
fork := true

// Avoid the [info]'s
outputStrategy := Some(StdoutOutput)

// Configure OSORT Algorithm: 
//     1. "bitonic" for standard Bitonic Sort (O(nlog^2n))
//     2. "bucket" for Bucket Oblivious Sort where the final step Butterfly Network are assumed to be done locally (O(6nlogn))
//     3. "bucket_strict" for Strict Bucket Oblivious Sort where the final step of Butterfly Network
//        ultilizing Oblivious Compaction and Oblivious Shuffle to avoid "local computation" (O(6nlogn + nlog^2n))
//
// Configure OCOMPACT Algorithm: 
//     1. "orcompact" for ORCompact from Sasy's https://eprint.iacr.org/2022/1333.pdf
//     2. "tight" for Tight Order-Preserving Compaction form Goodrich's https://arxiv.org/pdf/1103.5102
//
// Configure Batch Size (k): e.g., 4, 8, 16... (Should be the # of unique intermediate keys (defined in Rya paper by (k)))
//     Default set to "numUniqueKeys", thus it will be calculated by the program automatically. 
//     You can also set it manually, or "numUniqueKeys/10", "numUniqueKeys/100"
//     but notice that:
//     1. Bin-and-Sum requires >= 2 items to form a bucket pair. (BATCH_SIZE must >= 2)
//     2. If BATCH_SIZE >= input size ($N). Only 1 partial batch will be processed, and the algorithm will be very slow.
//     3. If BATCH_SIZE < number of unique keys ($numUniqueKeys). Keys will be split across multiple batches (valid but less efficient).

javaOptions ++= Seq(
  "-DOSORT_ALGO=bitonic",      // Choose from "bitonic", "bucket", and "bucket_strict".
  // BITONIC_VERSION (OSORT_ALGO=bitonic only): "recursive" (default) bitonic sort on arbitrary sizes,
  // "padded" pads every sort to the next power of two.
  "-DBITONIC_VERSION=recursive",
  "-DOCOMPACT_ALGO=orcompact", // Choose from "orcompact" and "tight", "orcompact" is tested to be faster.
  "-DBATCH_SIZE=numUniqueKeys",
    
  // "-DINPUT_FILE=random_2^24Rows_2^14Keys_2Cols.csv",
  // "-DKEY_COLUMN_NAME=column0"
  
  "-DINPUT_FILE=Weaver_0.csv", // You can also try Enron_Email from /Datasets & /Step0 or simulation data from /Python_Generate_Data
  "-DKEY_COLUMN_NAME=From"  // Selected key column for Input
)

// <<<< Assembly Fat Jar Settings for shell script execution >>>>
// These settings allow sbt to package a standalone JAR for Gramine SGX to run
assembly / mainClass := Some("Rya.Main")
assembly / assemblyJarName := "Rya_OHIST_Assembly.jar"
assembly / assemblyMergeStrategy := {
  case PathList("META-INF", xs @ _*) => MergeStrategy.discard
  case x if x.endsWith("reference.conf") => MergeStrategy.concat
  case x if x.endsWith("application.conf") => MergeStrategy.concat
  case _ => MergeStrategy.first
}
