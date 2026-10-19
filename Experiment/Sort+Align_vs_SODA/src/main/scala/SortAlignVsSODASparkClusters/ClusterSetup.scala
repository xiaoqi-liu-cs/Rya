package SortAlignVsSODASparkClusters

import java.io.File
import org.apache.spark.{SparkConf, SparkContext}

// =================================================================================================
// Single-node cluster mode (README_SortAlign_vs_SODA.md, "Single-node cluster").
//
// This package is the Spark harness (src/main/scala/SortAlignVsSODASpark) copied verbatim, package line
// changed, plus this file and the lines that end in "// [CLUSTER]" (SortAlignVsSODAJobs.scala: four calls
// of this object; IO/SaveResult.scala: the CSV name). run_/TEST_SortAlign_vs_SODA_Spark_Clusters.sh check that.
//
// The harness runs Spark in local mode: the W nodes are W task threads of ONE JVM, so the exchange and
// the gather never leave that process. Here the driver is started by SparkSubmit (client mode) against a
// Spark standalone Master on the same machine with one-core Workers (Clusters_Setup/single_node_cluster.sh).
// Every SparkContext gets W one-core executors, each a separate JVM (in sgx mode, a separate enclave),
// so every shuffle and every task result goes through Spark's authenticated, AES-encrypted network
// (loopback TCP) between processes, as between the machines of a cluster.
//
// Adapted from Experiment/Timing_Side_Channels/Rya_Jobs_Single_Node_Clusters_Timing
// (RyaJobsTiming.initSparkContext and prepareClusterExecutors, RyaJobs.main's class loader).
// =================================================================================================
object ClusterSetup {

  // The properties that the tasks read on the executor (OSort.recursive, BitonicSort*, OCompact,
  // SODAProtocol.debugSteps, EnclaveMemoryProbe). An executor is a separate JVM: the run script passes
  // them to the driver AND, through spark.executor.extraJavaOptions, to every executor;
  // prepareExecutors checks that both agree.
  val EXECUTOR_PROPS: Seq[String] = Seq("OSORT_IMPL", "BITONIC_BLOCK_KB", "OCOMPACT_ALGO", "DEBUG_TASK_STEPS", "MEMORY_MONITOR")

  private def propsHere: String = EXECUTOR_PROPS.map(k => s"$k=${sys.props.getOrElse(k, "")}").mkString(" ")

  // -----------------------------------------------------------------------------------------------
  // Class loader. SparkSubmit loads this jar in its own (application) class loader. After sc.stop()
  // the harness sets the context class loader to the system one, which does not see this jar, so the
  // next SparkContext could not load its classes. main() remembers the application loader first.
  // -----------------------------------------------------------------------------------------------
  @volatile private var appLoader: ClassLoader = null

  def rememberAppClassLoader(): Unit = appLoader = Thread.currentThread().getContextClassLoader

  def restoreAppClassLoader(): Unit = if (appLoader != null) Thread.currentThread().setContextClassLoader(appLoader)

  // -----------------------------------------------------------------------------------------------
  // The harness's SparkConf asks for local[W]. Point it at the standalone Master that SparkSubmit was
  // given (--master spark://...), with W one-core executors: W separate JVMs, one per node.
  // -----------------------------------------------------------------------------------------------
  def configure(conf: SparkConf, numWorkers: Int): Unit = {
    val master = sys.props.getOrElse("spark.master", "")
    require(master.startsWith("spark://"),
      s"SortAlignVsSODASparkClusters runs on a standalone cluster: start it with SparkSubmit --master spark://... (spark.master='$master')")
    conf.setMaster(master)
    conf.set("spark.executor.cores", "1")
    conf.set("spark.cores.max", numWorkers.toString)
    // Start only when all W executors have registered.
    conf.set("spark.scheduler.minRegisteredResourcesRatio", "1.0")
    conf.set("spark.scheduler.maxRegisteredResourcesWaitingTime", "3600s")
  }

  // -----------------------------------------------------------------------------------------------
  // Right after the SparkContext starts, before Step 0 (outside the timer):
  //   1. exactly W executors are registered;
  //   2. a barrier stage reaches all W of them at once (one task on every one-core executor): each
  //      reports its mode (native / direct / sgx) and its algorithm properties, which must be the driver's;
  //   3. in the same stage every executor starts its memory probe (-DMEMORY_MONITOR=true) and runs the
  //      harness's JIT warm-up of the current method with N = W. The executors of every SparkContext are
  //      new JVMs, so without it every repetition would time cold code (in local mode the warm-up in
  //      main() runs in the JVM that also runs the tasks).
  // -----------------------------------------------------------------------------------------------
  def prepareExecutors(sc: SparkContext, numWorkers: Int): Unit = {
    val registered = sc.statusTracker.getExecutorInfos.length - 1   // without the driver
    require(registered == numWorkers, s"Expected $numWorkers executors, registered $registered")
    val expectedMode = sys.props.getOrElse("CLUSTER_EXEC_MODE", "native")
    val expectedProps = propsHere
    val method = sys.props.getOrElse("CURRENT_METHOD", "")
    require(Methods.ALL.contains(method), s"CURRENT_METHOD='$method' is not a method")
    val reports = sc.parallelize(0 until numWorkers, numWorkers).barrier().mapPartitions { _ =>
      val mode = if (new File("/dev/attestation/attestation_type").exists) "sgx"
                 else if (new File("/dev/attestation").exists) "direct" else "native"
      val props = propsHere
      EnclaveMemoryProbe.start()
      SortAlignVsSODAJobs.runJITWarmup(Seq(method), numWorkers)
      Iterator((org.apache.spark.SparkEnv.get.executorId, mode, props))
    }.collect()
    val ids = reports.map(_._1).distinct
    require(ids.length == numWorkers, s"The barrier reached ${ids.length}/$numWorkers distinct executors: ${reports.mkString(", ")}")
    require(reports.forall(_._3 == expectedProps),
      s"Executor properties differ from the driver's ($expectedProps): ${reports.mkString(", ")}")
    require(reports.forall(_._2 == expectedMode), s"Expected $expectedMode executors: ${reports.mkString(", ")}")
    println(s"[Cluster] $registered separate executor JVMs (${reports.map(r => s"${r._1}=${r._2}").mkString(", ")}), $expectedProps; JIT warm-up of $method done on each")
  }
}
