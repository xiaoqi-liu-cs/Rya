name := "FourArmsJobs"
version := "0.1.0"
scalaVersion := "2.12.15"

val sparkVersion = "3.2.2"
libraryDependencies += "org.apache.spark" %% "spark-core" % sparkVersion % "provided"

Compile / mainClass := Some("Main")
fork := true
outputStrategy := Some(StdoutOutput)

assembly / mainClass := Some("Main")
assembly / assemblyJarName := "FourArmsJobs.jar"
assembly / assemblyOption ~= (_.withIncludeScala(false))
assembly / assemblyMergeStrategy := {
  case PathList("META-INF", "services", xs @ _*) => MergeStrategy.filterDistinctLines
  case PathList("META-INF", xs @ _*) => MergeStrategy.discard
  case "reference.conf" => MergeStrategy.concat
  case "application.conf" => MergeStrategy.concat
  case _ => MergeStrategy.first
}
