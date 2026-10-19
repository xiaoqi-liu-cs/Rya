package SortAlignVsSODASparkClusters

import org.apache.spark.HashPartitioner
import org.apache.spark.rdd.RDD
import org.apache.spark.storage.StorageLevel

// =================================================================================================
// The histogram methods compared by this harness, and their breakdown rows.
//   Sort+Align  Rya's single-sort local histogram (SortAlignProtocol/SortAlign.scala, copy of Rya_Jobs')
//               + Rya's treeAggregate of the local histograms to the driver
//   SODA-Paper  SODA's oblivious aggregate as in the paper (SODAProtocol, SODAStage1/2.paper*)
//   SODA-Code   SODA's oblivious aggregate as in the released code (SODAStage1/2.code*)
// Every run of every method gets the same input (InputLayout), the same SparkContext, the same timer
// boundaries and the same OSort (OSORT_IMPL); only the histogram algorithm differs.
// =================================================================================================
object Methods {
  val SORT_ALIGN = "Sort+Align"
  val SODA_PAPER: String = SODAVersion.SODA_PAPER
  val SODA_CODE: String = SODAVersion.SODA_CODE
  val ALL: Seq[String] = Seq(SORT_ALIGN, SODA_PAPER, SODA_CODE)

  def parse(s: String): String = s.toLowerCase.replaceAll("[^a-z]", "") match {
    case "sortalign" => SORT_ALIGN
    case "sodapaper" => SODA_PAPER
    case "sodacode" => SODA_CODE
    case _ => throw new IllegalArgumentException(s"Unknown METHODS entry '$s'. Options: ${ALL.mkString(", ")}")
  }

  // Step slots of Sort+Align (SODA's are SODAVersion.A3_OSORT .. A2_OLOCALFILTER).
  val SA_OSORT = 0          // 1.   OSORT over the partition's keys
  val SA_SCAN = 1           // 2.   linear scan: (key, count) at the last position of every run
  val SA_OCOMPACT = 2       // 3.   OALIGN step 1-2: pack [loc | count], OCompact the real entries forward
  val SA_OALIGN = 3         // 4-5. OALIGN step 3-4: repack into k slots, ReverseOCompact, extract
  val NUM_STEPS: Int = math.max(4, SODAVersion.NUM_STEPS)

  // A row of the [1] table. stage 1: local, on every node (before any communication); stage 2: SODA's
  // stage 2, on every node after the exchange; stage 3: the global combine (tasks + trusted driver).
  // A row's CPU is the sum of its step slots; a stage-3 row is the whole stage 3. Within a stage, the
  // shuffle-in and the stage's own glue (reading the keys into an array) go to its first row, the
  // build-out to its last row, so the rows of a stage add up to the stage exactly.
  final case class Row(name: String, steps: Seq[Int], stage: Int, what: String, code: String = "")

  def rows(m: String): Seq[Row] = m match {
    case SORT_ALIGN => Seq(
      Row("OSORT-KEY",    Seq(SA_OSORT),    1, "Sort+Align 1:   OSORT over the partition's keys"),
      Row("COUNT-SCAN",   Seq(SA_SCAN),     1, "Sort+Align 2:   linear scan, (key, count) at every run end"),
      Row("OCOMPACT",     Seq(SA_OCOMPACT), 1, "Sort+Align 3:   OALIGN 1-2, pack + OCompact of the real entries"),
      Row("OALIGN",       Seq(SA_OALIGN),   1, "Sort+Align 4-5: OALIGN 3-4, ReverseOCompact into the k slots"),
      Row("TREE-AGG",     Seq(),            3, "global:         Rya's treeAggregate of the W local histograms to the driver"))
    case _ => Seq(
      Row("OSORT-KEY",    Seq(SODAVersion.A3_OSORT),  1, "Alg. 3 L1:      OSort(P, key)",                           "obliv_agg_presort"),
      Row("AGG-SCAN",     Seq(SODAVersion.A3_SCAN, SODAVersion.A3_BUCKET), 1,
                                                         "Alg. 3 L2-8:    aggregation scan, bucket ids",            "stage-1 scan, bucket ids, cnts[b] += 1"),
      Row("OSORT-BUCKET", Seq(SODAVersion.A1_OSORT),  1, "Alg. 1 L3:      OSort(P, (bucket, valid, key))",          "sort by (is_dummy, partid, key, is_valid)"),
      Row("ODISTRIBUTE",  Seq(SODAVersion.A1_POS_PAD, SODAVersion.A1_ODISTRIBUTE), 1,
                                                         "Alg. 1 L4-12:   locations, padding, ODistribute, chunks", "calc() padding, fillers, chunks (no ODistribute)"),
      Row("OMERGE",       Seq(SODAVersion.S2_OMERGE), 2, "stage 2:        OMerge of the received buckets",          "SortHelper::new_with"),
      Row("AGG-SCAN-2",   Seq(SODAVersion.S2_SCAN),   2, "stage 2:        aggregation scan (\"a single scan\")",    "scan with merge_combiners"),
      Row("OLOCALFILTER", Seq(SODAVersion.A2_OLOCALFILTER), 2, "Alg. 2:         OLocalFilter",                      "obliv_local_filter"),
      Row("DRIVER-OMERGE", Seq(),                     3, "global:         the driver gathers the R_j and OMerges them into H"))
  }
  val CPU_TOTAL = "CPU-TOTAL"
}

// =================================================================================================
// The input of every method, laid out BEFORE the timer (data loading, not part of the measured run).
// No random distribution: the keys are placed on the W nodes as Rya's Step 1 would place the records
// (round-robin on the global index), so every method on every node starts from the same partition P.
// Only the keys are kept: a histogram reads nothing else. The order inside a partition does not matter
// (both methods start with an OSort of their partition).
// =================================================================================================
object InputLayout {
  def layoutKeys(keysRDD: RDD[Int], numWorkers: Int): RDD[Int] =
    keysRDD.zipWithIndex()
      .map { case (key, idx) => ((idx % numWorkers).toInt, key) }
      .partitionBy(new HashPartitioner(numWorkers))
      .values
      .persist(StorageLevel.MEMORY_AND_DISK_SER)
}
