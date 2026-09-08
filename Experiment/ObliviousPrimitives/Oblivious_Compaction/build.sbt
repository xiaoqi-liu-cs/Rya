name := "Rya"
version := "0.1.0"
scalaVersion := "2.12.17"

Compile / mainClass := Some("Rya.Main")

fork := true
outputStrategy := Some(StdoutOutput)

javaOptions ++= Seq(
  "-Xmx12G",
  "-Xms6G",
  "-DMIN_POWER=18",
  "-DMAX_POWER=24",
  "-DVALID_RATIO=0.33",   // Global ratio for Key:Dummy (0.1 means 1:9)
  "-DREPETITIONS=2",      // Number of times to repeat each experiment for averaging
  "-DEXTRA_TEST=100000,1000000,10000000" // Extra Test not a power of 2
)
