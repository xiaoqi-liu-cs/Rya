package Weave

import org.apache.spark.util.LongAccumulator

// =================================================================================================
// ONE definition of "phase I/O", shared by every phase of every arm.
//
// Why this exists
// ---------------
// Each arm used to open its own `tIn` window directly around its ingest loop, and each ingest loop
// does a different amount of NON-I/O work inside that window:
//
//   Rya    OHIST     iter.next()._1 into an ArrayBuilder          (builder growth inside the window)
//   Rya    OALLOC    iter.next() into a preallocated array        (no growth)
//   Weave  ALLOC     iter.next() + an assignmentMap HashMap probe + two ArrayBuilder appends
//   Opaque COLSORT   iter.next() into a preallocated Array(r)     (no growth)
//   *      reducer   iter.next() + builder growth + field decode
//
// So the `*_IN` columns of the five arms were not measuring the same thing, and the differences
// (routing probes, builder doubling, field decoding) are algorithm CPU, not I/O. Comparing those
// columns across arms was comparing different quantities.
//
// The contract this object enforces
// ---------------------------------
//   <phase>_IN   = the time to PULL this phase's input records out of its iterator, and nothing
//                  else. The iterator may be a Spark shuffle reader, a cached block or an upstream
//                  partition; what is charged is only the pull.
//   <phase>_OUT  = the time to MATERIALISE the tuples the next shuffle writer consumes.
//   <phase>_CPU  = the phase total minus IN minus OUT, i.e. everything the algorithm itself does.
//
// `pull` wraps an iterator so the pull is charged and the consumer's own work is not. It refills in
// fixed CHUNK-sized blocks, so System.nanoTime is amortised over CHUNK records (two calls per 65536
// records) and the extra footprint is one CHUNK-element reference buffer per partition. The records,
// their order and the work done on them are unchanged; only the boundary of the timer moves.
// =================================================================================================
object TimedIO {

  // Same chunk size the output-build timers in this codebase already use, so the IN and OUT columns
  // amortise their clock reads over the same number of records.
  final val CHUNK: Int = 65536

  /**
   * Charge the cost of draining `iter` to `inAcc`, and nothing that the caller does afterwards.
   *
   * @param inAcc    the phase's shuffle-in accumulator, or null to skip the attribution
   * @param totalAcc the phase's TOTAL accumulator. Pass null when the caller already measures a
   *                 region that encloses the consuming loop (the pull then happens inside it and
   *                 would be counted twice). Pass the total when there is no such enclosing region.
   */
  /**
   * The iterator `pull` hands back. `nanos` is how long THIS wrapper has spent pulling so far.
   *
   * A caller whose phase reports CPU as (total - in - out) never needs it: moving work out of the
   * IN window moves it into CPU automatically. Opaque's COLSORT has no total accumulator - its three
   * columns are independent and simply summed - so its caller subtracts `nanos` from the region it
   * charges to the CPU column, otherwise the pull would be counted in both.
   */
  // inPw / totalPw mirror inAcc / totalAcc per WORKER, for the timing side-channel experiment: the
  // same nanoseconds, charged to the partition that spent them instead of to one global total. Both
  // default to null, so every call site that does not care is unchanged.
  final class Pulled[T](iter: Iterator[T], inAcc: LongAccumulator, totalAcc: LongAccumulator,
                        inPw: PerWorkerAcc = null, totalPw: PerWorkerAcc = null,
                        inThreadCpuPw: PerWorkerAcc = null)
      extends Iterator[T] {

    /** Nanoseconds this wrapper has spent pulling from the wrapped iterator. */
    var nanos: Long = 0L

    // AnyRef, not Array[T]: a generic Array[T] would need a ClassTag at every call site. Every
    // element here is a tuple or a byte array, i.e. already a reference, so nothing is boxed.
    private val buf = new Array[AnyRef](CHUNK)
    private var filled = 0   // NOT `size`: Iterator inherits a public size from TraversableOnce
    private var ptr = 0

    private def fill(): Unit = {
      val cpuStart = if (inThreadCpuPw == null) -1L else WorkerRuntimeTiming.threadCpuNs()
      val t0 = System.nanoTime()
      filled = 0
      ptr = 0
      while (iter.hasNext && filled < CHUNK) {
        buf(filled) = iter.next().asInstanceOf[AnyRef]
        filled += 1
      }
      val d = System.nanoTime() - t0
      if (cpuStart >= 0L) {
        val cpuEnd = WorkerRuntimeTiming.threadCpuNs()
        if (cpuEnd >= cpuStart) inThreadCpuPw.addHere(cpuEnd - cpuStart)
      }
      nanos += d
      if (inAcc != null) inAcc.add(d)
      if (totalAcc != null) totalAcc.add(d)
      // Same nanoseconds, resolved to the worker that spent them.
      if (inPw != null) inPw.addHere(d)
      if (totalPw != null) totalPw.addHere(d)
    }

    override def hasNext: Boolean = {
      if (ptr >= filled) fill()
      ptr < filled
    }

    override def next(): T = {
      if (!hasNext) throw new NoSuchElementException("TimedIO.pull: iterator exhausted")
      val v = buf(ptr)
      buf(ptr) = null   // release the reference as soon as it is handed over
      ptr += 1
      v.asInstanceOf[T]
    }
  }

  /**
   * Charge the cost of draining `iter` to `inAcc`, and nothing that the caller does afterwards.
   *
   * @param inAcc    the phase's shuffle-in accumulator, or null to skip the attribution
   * @param totalAcc the phase's TOTAL accumulator. Pass null when the caller already measures a
   *                 region that encloses the consuming loop (the pull then happens inside it and
   *                 would be counted twice). Pass the total when there is no such enclosing region.
   */
  def pull[T](iter: Iterator[T], inAcc: LongAccumulator, totalAcc: LongAccumulator,
              inPw: PerWorkerAcc = null, totalPw: PerWorkerAcc = null,
              inThreadCpuPw: PerWorkerAcc = null): Pulled[T] =
    new Pulled[T](iter, inAcc, totalAcc, inPw, totalPw, inThreadCpuPw)

  /**
   * Drain an iterator that no job consumes, charging it exactly like any other phase input. Used by
   * the empty ("no reducer job") path, where the records still cross the network and still have to
   * be deserialised, but nothing reads them: without this the whole arrival was untimed and fell
   * into the plot's unattributed residual, which the figure labels as communication.
   */
  def drain[T](iter: Iterator[T], inAcc: LongAccumulator, totalAcc: LongAccumulator,
               inPw: PerWorkerAcc = null, totalPw: PerWorkerAcc = null): Iterator[T] =
    pull(iter, inAcc, totalAcc, inPw, totalPw)
}
