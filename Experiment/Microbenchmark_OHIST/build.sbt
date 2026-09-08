name := "OHIST_Benchmark"
version := "0.1.0"
scalaVersion := "2.12.17"

// Directly point to the new OHIST Benchmark as the default main class
Compile / mainClass := Some("Rya.BenchmarkOHIST")

fork := true
outputStrategy := Some(StdoutOutput)

// --- Assembly Fat Jar Settings ---
assembly / mainClass := Some("Rya.BenchmarkOHIST")
// UPDATED: New Jar name for the OHIST experiment
assembly / assemblyJarName := "Rya_Benchmark_OHIST_Assembly.jar"
assembly / assemblyMergeStrategy := {
  case PathList("META-INF", xs @ _*) => MergeStrategy.discard
  case x if x.endsWith("reference.conf") => MergeStrategy.concat
  case x if x.endsWith("application.conf") => MergeStrategy.concat
  case _ => MergeStrategy.first
}

