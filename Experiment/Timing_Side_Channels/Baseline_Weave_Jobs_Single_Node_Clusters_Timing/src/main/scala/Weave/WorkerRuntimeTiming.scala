package Weave

import java.lang.management.ManagementFactory
import org.apache.spark.SparkContext

/** Additional diagnostics for the existing per-partition elapsed-time measurements. */
object WorkerRuntimeTiming {
  final case class Snapshot(threadCpuNs: Long, jvmGcMs: Long)

  private lazy val threadBean = ManagementFactory.getThreadMXBean
  private lazy val gcBeans = ManagementFactory.getGarbageCollectorMXBeans
  private lazy val threadCpuClockEnabled =
    sys.props.getOrElse("TIMING_EXEC_MODE", "native").equalsIgnoreCase("native")

  /** Gramine 1.9 does not provide a distinct thread CPU clock, even when the JVM reports support. */
  def threadCpuNs(): Long =
    if (!threadCpuClockEnabled) -1L
    else try {
      if (!threadBean.isCurrentThreadCpuTimeSupported) -1L
      else {
        if (!threadBean.isThreadCpuTimeEnabled) threadBean.setThreadCpuTimeEnabled(true)
        threadBean.getCurrentThreadCpuTime
      }
    } catch { case _: UnsupportedOperationException => -1L; case _: SecurityException => -1L }

  /** JVM-wide GC collection-time counter. Overlapping tasks can observe the same collection. */
  def jvmGcMs(): Long = try {
    val it = gcBeans.iterator()
    var total = 0L
    var available = false
    while (it.hasNext) {
      val ms = it.next().getCollectionTime
      if (ms >= 0L) { total += ms; available = true }
    }
    if (available) total else -1L
  } catch { case _: UnsupportedOperationException => -1L; case _: SecurityException => -1L }

  def snapshot(): Snapshot = Snapshot(threadCpuNs(), jvmGcMs())
}

/** One set of counters for a phase. All counters are charged to TaskContext.partitionId(). */
final class PhaseRuntimeTiming(name: String, numWorkers: Int)(implicit sc: SparkContext) extends Serializable {
  val totalThreadCpuPw = PerWorkerAcc.register(sc, s"${name}_ThreadCPU_Total", numWorkers)
  val inputThreadCpuPw = PerWorkerAcc.register(sc, s"${name}_ThreadCPU_In", numWorkers)
  val outputThreadCpuPw = PerWorkerAcc.register(sc, s"${name}_ThreadCPU_Out", numWorkers)
  val jvmGcWindowPw = PerWorkerAcc.register(sc, s"${name}_JVM_GC_Window", numWorkers)
  val observedPw = PerWorkerAcc.register(sc, s"${name}_Runtime_Observed", numWorkers)

  private def cpuDelta(start: WorkerRuntimeTiming.Snapshot, end: WorkerRuntimeTiming.Snapshot): Long =
    if (start.threadCpuNs >= 0L && end.threadCpuNs >= start.threadCpuNs)
      end.threadCpuNs - start.threadCpuNs else -1L

  /** A timed interval contributing to TOTAL, including input/output if enclosed by the interval. */
  def recordTotal(start: WorkerRuntimeTiming.Snapshot): Unit = {
    val end = WorkerRuntimeTiming.snapshot()
    observedPw.addHere(1L)
    val cpu = cpuDelta(start, end)
    if (cpu >= 0L) totalThreadCpuPw.addHere(cpu)
    if (start.jvmGcMs >= 0L && end.jvmGcMs >= start.jvmGcMs)
      jvmGcWindowPw.addHere((end.jvmGcMs - start.jvmGcMs) * 1000000L)
  }

  /** Output construction already enclosed by recordTotal (the reducer job). */
  def recordNestedOutput(start: WorkerRuntimeTiming.Snapshot): Unit = {
    val cpu = cpuDelta(start, WorkerRuntimeTiming.snapshot())
    if (cpu >= 0L) outputThreadCpuPw.addHere(cpu)
  }

  /** Output construction after the main interval (the allocator's lazy output iterator). */
  def recordSeparateOutput(start: WorkerRuntimeTiming.Snapshot): Unit = {
    val end = WorkerRuntimeTiming.snapshot()
    val cpu = cpuDelta(start, end)
    if (cpu >= 0L) {
      totalThreadCpuPw.addHere(cpu)
      outputThreadCpuPw.addHere(cpu)
    }
    if (start.jvmGcMs >= 0L && end.jvmGcMs >= start.jvmGcMs)
      jvmGcWindowPw.addHere((end.jvmGcMs - start.jvmGcMs) * 1000000L)
  }

  /** NaN means this worker's thread CPU clock did not produce a usable phase measurement. */
  def computeThreadCpuSeconds: Array[Double] = {
    val t = totalThreadCpuPw.value
    val i = inputThreadCpuPw.value
    val o = outputThreadCpuPw.value
    val observed = observedPw.value
    Array.tabulate(t.length) { w =>
      val compute = t(w) - i(w) - o(w)
      if (observed(w) == 0L || t(w) <= 0L || compute < 0L) Double.NaN
      else compute / 1e9
    }
  }
}
