name := "Oblivious-Sorting-Benchmark"
version := "0.1.0"
scalaVersion := "2.12.17"

Compile / mainClass := Some("Rya.Main")

// Enable forking to pass Java options
fork := true

// Avoid the [info]'s
outputStrategy := Some(StdoutOutput)

javaOptions ++= Seq(
  "-Xmx8G",                // Increased heap size due to Bucket Sort object allocation overhead
  "-Xms6G",
  
  "-DWARMUP_SIZE=65536",   // Warmup with 2^16 (64k)
  "-DWARMUP_LOOPS=3",      // Repetition for warmups

  "-DMIN_POWER=24",        // Start testing from N = 2^16
  "-DMAX_POWER=26",        // End testing at N = 2^21 (Adjust based on your RAM)
  "-DITERATIONS=1",        // Number of test runs per N for averaging
  
  
  "-DTEST_STRICT=false",    // Set to "false" to skip BucketObliviousSort_Strict
  
  "-DCHECK_CORRECTNESS=false", // Switch to "true" or "false" for the correctness validation after sorting
 
  // Test specific custom dataset sizes.
  "-DEXTRA_TESTS="
)
