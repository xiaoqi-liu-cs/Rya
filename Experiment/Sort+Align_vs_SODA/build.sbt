// Four jars, each built from its own source directory under src/main/scala; directory = package = jar name:
//   SortAlignVsSODASpark (root) SortAlignVsSODASpark/        the Spark harness
//                               -> target/scala-2.12/SortAlignVsSODASpark.jar
//                               build: sbt clean assembly
//   SortAlignVsSODAComputeOnly  SortAlignVsSODAComputeOnly/  computation only, no Spark
//                               -> build/ComputeOnly/target/scala-2.12/SortAlignVsSODAComputeOnly.jar
//                               build: sbt SortAlignVsSODAComputeOnly/clean SortAlignVsSODAComputeOnly/assembly
//   SODAVisualization           SODAVisualization/           SODA-Paper step by step, no Spark
//                               -> build/SODAVisualization/target/scala-2.12/SODAVisualization.jar
//                               build: sbt SODAVisualization/clean SODAVisualization/assembly
//   SortAlignVsSODASparkClusters      SortAlignVsSODASparkClusters/      the Spark harness on a single-node standalone
//                               cluster (one JVM per node) -> build/SparkClusters/target/scala-2.12/SortAlignVsSODASparkClusters.jar
//                               build: sbt SortAlignVsSODASparkClusters/clean SortAlignVsSODASparkClusters/assembly
// The other jars hold verbatim copies of the harness's files (the cluster jar: plus ClusterSetup.scala and
// the lines marked "// [CLUSTER]"); their run scripts check the copies against
// src/main/scala/SortAlignVsSODASpark before building.
ThisBuild / version := "0.1.0"
ThisBuild / scalaVersion := "2.12.17"

// Spark Dependencies
val sparkVersion = "3.2.2"

val fatJarMerge = Seq(
  assembly / assemblyMergeStrategy := {
    case PathList("META-INF", "services", xs @ _*) => MergeStrategy.filterDistinctLines
    case PathList("META-INF", xs @ _*) => MergeStrategy.discard
    case "reference.conf" => MergeStrategy.concat
    case "application.conf" => MergeStrategy.concat
    case _ => MergeStrategy.first
  }
)

// The source directory of one jar (one per project, so no jar compiles another one's files).
def onlySources(dir: String) =
  Compile / unmanagedSourceDirectories := Seq((ThisBuild / baseDirectory).value / "src" / "main" / "scala" / dir)

lazy val SortAlignVsSODASpark = (project in file("."))
  .settings(
    name := "SortAlignVsSODASpark",
    onlySources("SortAlignVsSODASpark"),
    libraryDependencies ++= Seq(
      "org.apache.spark" %% "spark-core" % sparkVersion % "provided" // Use "provided" if running via spark-submit, remove it if running via java -jar fat jar. Since we use java -jar, keep it normal.
    ),
    libraryDependencies += "org.apache.spark" %% "spark-core" % sparkVersion,
    Compile / mainClass := Some("SortAlignVsSODASpark.SortAlignVsSODAJobs"),
    fork := true,
    outputStrategy := Some(StdoutOutput),
    // --- Assembly Fat Jar Settings ---
    assembly / mainClass := Some("SortAlignVsSODASpark.SortAlignVsSODAJobs"),
    assembly / assemblyJarName := "SortAlignVsSODASpark.jar",
    fatJarMerge
  )

lazy val SortAlignVsSODAComputeOnly = (project in file("build/ComputeOnly"))
  .settings(
    name := "SortAlignVsSODAComputeOnly",
    onlySources("SortAlignVsSODAComputeOnly"),
    assembly / mainClass := Some("SortAlignVsSODAComputeOnly.ComputeOnlyBenchmark"),
    assembly / assemblyJarName := "SortAlignVsSODAComputeOnly.jar",
    fatJarMerge
  )

lazy val SODAVisualization = (project in file("build/SODAVisualization"))
  .settings(
    name := "SODAVisualization",
    onlySources("SODAVisualization"),
    assembly / mainClass := Some("SODAVisualization.SODAVisualization"),
    assembly / assemblyJarName := "SODAVisualization.jar",
    fatJarMerge
  )

// Spark is "provided": SparkSubmit (driver) and the Workers (executors) load it from $SPARK_HOME/jars,
// so the jar that every executor fetches holds only this package (and the Scala library).
lazy val SortAlignVsSODASparkClusters = (project in file("build/SparkClusters"))
  .settings(
    name := "SortAlignVsSODASparkClusters",
    onlySources("SortAlignVsSODASparkClusters"),
    libraryDependencies += "org.apache.spark" %% "spark-core" % sparkVersion % "provided",
    assembly / mainClass := Some("SortAlignVsSODASparkClusters.SortAlignVsSODAJobs"),
    assembly / assemblyJarName := "SortAlignVsSODASparkClusters.jar",
    fatJarMerge
  )
