name := "OALLOC_Benchmark"
version := "0.1.0"
scalaVersion := "2.12.17"

Compile / mainClass := Some("Rya.BenchmarkOALLOC")

fork := true
outputStrategy := Some(StdoutOutput)

// --- Assembly Fat Jar Settings ---
assembly / mainClass := Some("Rya.BenchmarkOALLOC")
assembly / assemblyJarName := "Rya_Benchmark_OALLOC_Assembly.jar"
assembly / assemblyMergeStrategy := {
  case PathList("META-INF", xs @ _*) => MergeStrategy.discard
  case x if x.endsWith("reference.conf") => MergeStrategy.concat
  case x if x.endsWith("application.conf") => MergeStrategy.concat
  case _ => MergeStrategy.first
}

