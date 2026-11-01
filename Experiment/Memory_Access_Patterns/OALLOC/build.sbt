name := "Balanced_Allocation"
version := "0.1.0"
scalaVersion := "2.12.17"

Compile / mainClass := Some("Rya.Main")

fork := true
outputStrategy := Some(StdoutOutput)

// --- OALLOC Configurations ---
// Configure OSORT Algorithm: 
//     1. "bitonic" for standard Bitonic Sort (O(nlog^2n))
//     2. "bucket" for Bucket Oblivious Sort where the final step Butterfly Network are assumed to be done locally (O(6nlogn))
//     3. "bucket_strict" for Strict Bucket Oblivious Sort where the final step of Butterfly Network
//        ultilizing Oblivious Compaction and Oblivious Shuffle to avoid "local computation" (O(6nlogn + nlog^2n))
//
// Configure OSHUFFLE Algorithm: (Used only when set OSORT=bucket_strict) 
//     1. "bitonic" for standard Bitonic Shuffle
//     2. "orshuffle" for ORShuffle from Sasy's https://eprint.iacr.org/2022/1333.pdf
//
// Configure OCOMPACT Algorithm: 
//     1. "orcompact" for ORCompact from Sasy's https://eprint.iacr.org/2022/1333.pdf
//     2. "tight" for Tight Order-Preserving Compaction form Goodrich's https://arxiv.org/pdf/1103.5102
// 
// NUM_REDUCERS: Number of reducers (r) for the Allocation phase
// ALPHA: Load balancing factor from paper
// INPUT_FILE: The CSV assigned to the specific Weaver
// KEY_COLUMN_NAME: Ensure this matches the key column header in your CSV

javaOptions ++= Seq(
  "-Xmx8G",  // Xmx: Increase the memory limit of JVM
  
  // Configuration for Oblivious Primitives
  "-DOSORT_ALGO=bitonic",       // Choose from "bitonic", "bucket", and "bucket_strict".
  // BITONIC_VERSION (OSORT_ALGO=bitonic only; OALLOC and EnigMap both sort with OSORT_Record):
  //   "recursive" (default) bitonic sort on arbitrary sizes, "padded" pads every sort to the next power of two.
  "-DBITONIC_VERSION=recursive",
  "-DSHUFFLE_ALGO=orshuffle",   // Used only when OSORT_ALGO=bucket_strict
  "-DOCOMPACT_ALGO=orcompact",  // Choose from "orcompact" and "tight", "orcompact" is tested to be faster.
  
  // Configuration for EnigMap, best performance when PAGE_SIZES=8192 or 16384 B
  "-DPAGE_SIZES=8192",
  
  "-DALPHA=1.5",  // For the current Weaver, each Reducer will receive: n_r = alpha * n_w/r
  // OALLOC security parameter (paper Alg. 5, Thm. 5.4), OALLOC only:
  //   "lambda" (default) every weaver sends C(lambda) = ceil(n_r/w + sqrt(4*lambda*n_r/w) + 2*lambda) pairs to every
  //            reducer, C(lambda) - RealCnt of them dummies; "off" keeps the previous coin-flip padding.
  "-DOALLOC_SECURITY=lambda",
  "-DLAMBDA=20",  // statistical security parameter; on a toy input C(lambda) is mostly 2*lambda (try 3 to see small partitions)
  "-DNUM_REDUCERS=3",
  "-DNUM_WEAVERS=3",
  
  // "-DINPUT_FILE=random_2^24Rows_2^14Keys_2Cols.csv",
  // "-DKEY_COLUMN_NAME=column0",
  
  "-DINPUT_FILE=Weaver_0.csv", // You can also try Enron_Email from /Datasets & /Step0 or simulation data from /Python_Generate_Data
  "-DKEY_COLUMN_NAME=From",    // Selected key column for Input
  
  "-DCHECK_CORRECTNESS=true", // CheckCorrectness?
  "-DSKIP_ENIGMAP=true"       // Set to true to skip the Baseline (EnigMap) method.
)

// <<<< Assembly Fat Jar Settings for shell script execution >>>>
// These settings allow sbt to package a standalone JAR for Native Java execution
assembly / mainClass := Some("Rya.Main")
assembly / assemblyJarName := "Rya_OALLOC_Assembly.jar"
assembly / assemblyMergeStrategy := {
  case PathList("META-INF", xs @ _*) => MergeStrategy.discard
  case x if x.endsWith("reference.conf") => MergeStrategy.concat
  case x if x.endsWith("application.conf") => MergeStrategy.concat
  case _ => MergeStrategy.first
}
