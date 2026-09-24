package Weave

import org.apache.spark.TaskContext
import org.apache.spark.SparkContext
import org.apache.spark.util.AccumulatorV2

// =================================================================================================
// Per-worker timing, for the timing side-channel experiment.
//
// The ordinary LongAccumulator columns sum every worker's time and the report divides by the worker
// count, so a phase that is fast on one worker and slow on another reports the same average as a
// phase that is uniform. That average is exactly what hides a timing side channel: the question this
// project asks is whether ONE worker's CPU time depends on the data it happened to receive.
//
// PerWorkerAcc keeps one running total per Spark partition instead of one global total. A partition
// is a worker: Rya runs one weaver and one reducer per partition, so partitionId IS the worker id.
// The extra slot at the end holds the work the DRIVER did (TaskContext.get() is null there), which
// some reducer jobs charge on the master and which therefore belongs to no worker.
//
// Cost: one accumulator per column instead of one, each carrying numWorkers+1 longs. The add path is
// an array increment, the same as LongAccumulator, so it does not change what is measured.
// =================================================================================================
class PerWorkerAcc(val numWorkers: Int) extends AccumulatorV2[(Int, Long), Array[Long]] {

  // numWorkers slots for the partitions, plus one for the driver.
  private var totals: Array[Long] = new Array[Long](numWorkers + 1)

  /** Index of the slot that holds driver-side work. */
  def driverSlot: Int = numWorkers

  override def isZero: Boolean = {
    var i = 0
    while (i < totals.length) { if (totals(i) != 0L) return false; i += 1 }
    true
  }

  override def copy(): PerWorkerAcc = {
    val c = new PerWorkerAcc(numWorkers)
    c.totals = totals.clone()
    c
  }

  override def reset(): Unit = totals = new Array[Long](numWorkers + 1)

  override def add(v: (Int, Long)): Unit = {
    val slot = v._1
    if (slot >= 0 && slot < totals.length) totals(slot) += v._2
  }

  override def merge(other: AccumulatorV2[(Int, Long), Array[Long]]): Unit = other match {
    case o: PerWorkerAcc =>
      val src = o.totals
      var i = 0
      while (i < totals.length && i < src.length) { totals(i) += src(i); i += 1 }
    case _ =>
      throw new UnsupportedOperationException(s"cannot merge ${this.getClass.getName} with ${other.getClass.getName}")
  }

  override def value: Array[Long] = totals

  /**
   * Charge `nanos` to whichever worker is executing this code. Called from inside a task, it resolves
   * the partition through TaskContext, so no call site has to thread a worker index through. Called
   * on the driver (TaskContext.get() is null) it charges the driver slot.
   */
  def addHere(nanos: Long): Unit = {
    val tc = TaskContext.get()
    val slot =
      if (tc == null) driverSlot
      else {
        val p = tc.partitionId()
        if (p >= 0 && p < numWorkers) p else driverSlot
      }
    add((slot, nanos))
  }

  /** Seconds per worker, driver slot included, in slot order. */
  def seconds: Array[Double] = totals.map(_ / 1e9)
}

object PerWorkerAcc {
  /** Create and register one, so it shows up in the Spark UI under `name` like the Long ones do. */
  def register(sc: SparkContext, name: String, numWorkers: Int): PerWorkerAcc = {
    val acc = new PerWorkerAcc(numWorkers)
    sc.register(acc, name)
    acc
  }
}

/**
 * One phase, broken down per worker. `in`, `cpu` and `out` all have numWorkers+1 entries: one per
 * worker, then the driver. CPU is derived the same way the averaged report derives it, per worker:
 * CPU = total - in - out.
 */
case class PhaseTimePerWorker(name: String, in: Array[Double], cpu: Array[Double], out: Array[Double]) {
  def total(w: Int): Double = in(w) + cpu(w) + out(w)
  def numSlots: Int = in.length

  /** max/min over the WORKER slots only; the driver slot is not a worker. 0 when min is 0. */
  private def spreadOf(v: Array[Double]): Double = {
    val workers = v.dropRight(1)
    if (workers.isEmpty) 0.0
    else {
      val mn = workers.min
      val mx = workers.max
      if (mn <= 0.0) 0.0 else mx / mn
    }
  }

  def cpuSpread: Double = spreadOf(cpu)
  def inSpread: Double = spreadOf(in)
  def totalSpread: Double = spreadOf(Array.tabulate(numSlots)(total))
}
