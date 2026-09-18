name := "NativeSparkJobs"
version := "0.1.0"
// The Scala version Spark 3.2.2 is built with. On the cluster the Scala library
// comes from $SPARK_HOME/jars, so compile against exactly that version.
scalaVersion := "2.12.15"

// Spark Dependencies
val sparkVersion = "3.2.2"
// "provided": the cluster starts NativeSparkJobs through SparkSubmit, which already puts
// $SPARK_HOME/jars on the classpath of the driver and of every executor.
libraryDependencies += "org.apache.spark" %% "spark-core" % sparkVersion % "provided"

Compile / mainClass := Some("NativeSpark.NativeSparkJobsClusters")
fork := true
outputStrategy := Some(StdoutOutput)

// --- Assembly Jar Settings ---
assembly / mainClass := Some("NativeSpark.NativeSparkJobsClusters")
assembly / assemblyJarName := "NativeSparkJobs.jar"
// Leave Scala out of the JAR for the same reason Spark is "provided".
assembly / assemblyOption ~= (_.withIncludeScala(false))
assembly / assemblyMergeStrategy := {
  case PathList("META-INF", "services", xs @ _*) => MergeStrategy.filterDistinctLines
  case PathList("META-INF", xs @ _*) => MergeStrategy.discard
  case "reference.conf" => MergeStrategy.concat
  case "application.conf" => MergeStrategy.concat
  case _ => MergeStrategy.first
}
