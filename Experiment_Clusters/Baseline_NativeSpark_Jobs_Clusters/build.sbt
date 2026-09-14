name := "BaselineNativeSparkJobs"
version := "0.1.0"
scalaVersion := "2.12.17"

// Spark Dependencies
val sparkVersion = "3.2.2"
libraryDependencies ++= Seq(
  "org.apache.spark" %% "spark-core" % sparkVersion % "provided" // Use "provided" if running via spark-submit, remove it if running via java -jar fat jar. Since we use java -jar, keep it normal.
)
libraryDependencies += "org.apache.spark" %% "spark-core" % sparkVersion

Compile / mainClass := Some("NativeSpark.NativeSparkJobs")
fork := true
outputStrategy := Some(StdoutOutput)

// --- Assembly Fat Jar Settings ---
assembly / mainClass := Some("NativeSpark.NativeSparkJobs")
assembly / assemblyJarName := "NativeSparkJobs.jar"
assembly / assemblyMergeStrategy := {
  case PathList("META-INF", "services", xs @ _*) => MergeStrategy.filterDistinctLines
  case PathList("META-INF", xs @ _*) => MergeStrategy.discard
  case "reference.conf" => MergeStrategy.concat
  case "application.conf" => MergeStrategy.concat
  case _ => MergeStrategy.first
}
