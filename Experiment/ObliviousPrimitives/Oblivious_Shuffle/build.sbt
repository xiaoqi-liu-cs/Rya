name := "Rya"
version := "0.1.0"
scalaVersion := "2.12.17"

Compile / mainClass := Some("Rya.Main")

// Enable forking to pass Java options
fork := true

// Avoid the [info]'s
outputStrategy := Some(StdoutOutput)

javaOptions ++= Seq(
  "-Xmx8G",
  "-Xms6G",
  "-DWARMUP_SIZE=131072",  // Warmup with 2^17
  "-DWARMUP_LOOPS=5",      // Repetition for warmups

  "-DMIN_POWER=19",        // Start testing from N = 2^19
  "-DMAX_POWER=26",        // End testing at N = 2^24
  "-DITERATIONS=1",        // Number of test runs per N for averaging
  
  // Test specific custom dataset sizes.
  "-DEXTRA_TESTS="
)
