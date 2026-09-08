name := "Rya_Benchmark_EnigMap"
version := "0.1.0"
scalaVersion := "2.12.17"

// >>> MODIFIED: Set default main class to EnigMap's Main
Compile / mainClass := Some("Rya.Main")

fork := true
outputStrategy := Some(StdoutOutput)

// --- Assembly Fat Jar Settings ---
// >>> MODIFIED: Set assembly defaults for EnigMap
assembly / mainClass := Some("Rya.Main")
assembly / assemblyJarName := "Rya_Benchmark_EnigMap_Assembly.jar"

assembly / assemblyMergeStrategy := {
  case PathList("META-INF", xs @ _*) => MergeStrategy.discard
  case x if x.endsWith("reference.conf") => MergeStrategy.concat
  case x if x.endsWith("application.conf") => MergeStrategy.concat
  case _ => MergeStrategy.first
}
