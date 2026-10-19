package SortAlignVsSODASparkClusters

import java.lang.management.{BufferPoolMXBean, ManagementFactory}
import scala.io.Source

// ===============================================================================================
// What the executor's 32 GB enclave actually holds.
//
// Spark's own ExecutorMetrics give the JVM's view: heap in use, non-heap (metaspace / code cache /
// compressed class space), NIO direct buffers, and the two Spark memory pools that live INSIDE the
// heap. They cannot see the two numbers that decide whether an SGX run survives:
//
//   1. how much of the enclave is in use at all, and
//   2. how much of that is not the Java heap - Gramine's own LibOS structures, the JVM's C++ heap,
//      thread stacks, GC metadata, JIT'd code beyond the code cache, Netty's pooled arenas.
//
// Gramine gives each enclave its own /proc, where MemTotal is the enclave size from the manifest,
// so (MemTotal - MemAvailable) is everything inside the enclave and the difference to the JVM's own
// numbers is (2). In native mode the same files are the host's, so the used figure is the machine's
// and only the JVM columns are meaningful - the report says which mode it is.
//
// A daemon thread samples it: the peak of a reducer task happens in the middle of the task (right
// before OSORT), never at a point Spark would look at on its own.
// ===============================================================================================
object EnclaveMemoryProbe {

  // Index of every value in the snapshot passed back to the driver.
  final val TOTAL = 0      // enclave size          (Gramine /proc/meminfo MemTotal)
  final val USED = 1       // enclave in use        (MemTotal - MemAvailable)
  final val RSS = 2        // /proc/self/status VmRSS, -1 when Gramine does not provide it
  final val HEAP = 3       // JVM heap in use
  final val NONHEAP = 4    // JVM non-heap in use   (metaspace + code cache + compressed class space)
  final val DIRECT = 5     // NIO / Netty direct buffers
  final val THREADS = 6    // live JVM threads      (x -Xss is native memory nobody else counts)
  final val HEAP_C = 7     // JVM heap COMMITTED    (pages the GC took from the OS, used or not)
  final val NONHEAP_C = 8  // JVM non-heap committed
  final val HEAP_MAX = 9   // -Xmx: address space the heap reserves the moment the JVM starts
  final val NATIVE_RES = 10 // -XX:MaxMetaspaceSize + CompressedClassSpaceSize + ReservedCodeCacheSize
                            //  + MaxDirectMemorySize: the rest of what the JVM reserves up front
  final val NVALUES = 11

  @volatile private var totalKb = -1L
  // Two views of the same run:
  //   peak    - the maximum of each value on its own (they need not occur at the same moment)
  //   atPeak  - every value from the ONE sample in which the Java heap in use was largest, i.e. the
  //             moment an OutOfMemoryError would come from. Only these add up, so the report derives
  //             "the rest" from them and never subtracts peaks taken at different moments.
  // -1 marks "this /proc file does not exist here"; 0 is a legitimate reading for the JVM values.
  private val peak = Array.fill(NVALUES)(-1L)
  private val atPeak = Array.fill(NVALUES)(-1L)
  private var largest = -1L
  private var started = false

  /** -DMEMORY_MONITOR=true. Read in the JVM that samples, so executors must get it too. */
  def enabled: Boolean = sys.props.getOrElse("MEMORY_MONITOR", "false").trim.equalsIgnoreCase("true")

  /** Idempotent: the first task on this executor starts the sampler, the rest are no-ops. */
  def start(): Unit = synchronized {
    if (started || !enabled) return
    started = true
    val ms = try sys.props.getOrElse("MEM_PROBE_MS", "250").toLong catch { case _: Throwable => 250L }
    if (ms <= 0) return   // -DMEM_PROBE_MS=0 switches the probe off
    sample()
    val t = new Thread(new Runnable {
      override def run(): Unit = while (true) { sample(); Thread.sleep(ms) }
    })
    t.setDaemon(true)
    t.setName("rya-mem-probe")
    t.start()
  }

  /** peak ++ atPeak for this executor (2 * NVALUES values), collected by the driver at the end of the repetition. */
  def snapshot(): Array[Long] = synchronized {
    sample()
    peak ++ atPeak
  }

  private def sample(): Unit = {
    val mem = ManagementFactory.getMemoryMXBean
    val heap = mem.getHeapMemoryUsage
    val nonHeap = mem.getNonHeapMemoryUsage
    var direct = 0L
    val pools = ManagementFactory.getPlatformMXBeans(classOf[BufferPoolMXBean]).iterator()
    while (pools.hasNext) { val b = pools.next(); if (b.getName == "direct") direct = b.getMemoryUsed }

    if (totalKb < 0) totalKb = procKb("/proc/meminfo", "MemTotal:")
    val avail = procKb("/proc/meminfo", "MemAvailable:")
    val rest = if (avail >= 0) avail else procKb("/proc/meminfo", "MemFree:")
    val rssKb = procKb("/proc/self/status", "VmRSS:")

    val cur = new Array[Long](NVALUES)
    cur(TOTAL) = if (totalKb > 0) totalKb * 1024L else -1L
    cur(USED) = if (totalKb > 0 && rest >= 0) (totalKb - rest) * 1024L else -1L
    cur(RSS) = if (rssKb >= 0) rssKb * 1024L else -1L
    cur(HEAP) = heap.getUsed
    cur(NONHEAP) = nonHeap.getUsed
    cur(DIRECT) = direct
    cur(THREADS) = ManagementFactory.getThreadMXBean.getThreadCount.toLong
    cur(HEAP_C) = heap.getCommitted
    cur(NONHEAP_C) = nonHeap.getCommitted
    cur(HEAP_MAX) = heap.getMax
    cur(NATIVE_RES) = nativeReserved

    synchronized {
      var i = 0
      while (i < NVALUES) { raise(i, cur(i)); i += 1 }
      if (cur(HEAP) > largest) { largest = cur(HEAP); System.arraycopy(cur, 0, atPeak, 0, NVALUES) }
    }
  }

  private def raise(i: Int, v: Long): Unit = if (v > peak(i)) peak(i) = v

  // With edmm_enable = false Gramine maps the WHOLE enclave at start-up, so what its /proc/meminfo
  // calls "used" is the address space it has handed out - dominated by what the JVM reserves before
  // it allocates anything. These are the flags that reserve it, straight from the VM.
  private lazy val nativeReserved: Long = {
    val flags = Seq("MaxMetaspaceSize", "CompressedClassSpaceSize", "ReservedCodeCacheSize", "MaxDirectMemorySize")
    try {
      val bean = ManagementFactory.getPlatformMXBean(classOf[com.sun.management.HotSpotDiagnosticMXBean])
      flags.map(f => try bean.getVMOption(f).getValue.toLong catch { case _: Throwable => 0L }).sum
    } catch { case _: Throwable => 0L }
  }

  /** The value of `key` in a /proc file, in kB, or -1 when the file or the key is not there. */
  private def procKb(path: String, key: String): Long =
    try {
      val src = Source.fromFile(path)
      try {
        var v = -1L
        val lines = src.getLines()
        while (v < 0 && lines.hasNext) {
          val line = lines.next()
          if (line.startsWith(key)) {
            val parts = line.trim.split("\\s+")
            if (parts.length >= 2) v = try parts(1).toLong catch { case _: NumberFormatException => -1L }
          }
        }
        v
      } finally src.close()
    } catch { case _: Throwable => -1L }
}
