package SODAVisualization

// =================================================================================================
// COPY of `object SODAVersion` from SortAlignVsSODASpark/SODAProtocol/SODAProtocol.scala (the Spark harness), lines unchanged.
// The rest of SODAProtocol.scala (the Spark protocol) is not used here.
// run_SODA_Visualization.sh checks that this object is still identical to the original.
// =================================================================================================
object SODAVersion {
  val SODA_PAPER = "SODA-Paper"
  val SODA_CODE = "SODA-Code"

  // ---- Step slots, named by the SODA paper's algorithm lines (SODA-Code: the released function) ----
  val A3_OSORT = 0          // Alg. 3 L1     OSort(P, key)                    | obliv_agg_presort
  val A3_SCAN = 1           // Alg. 3 L2     aggregation scan                 | stage-1 scan
  val A3_BUCKET = 2         // Alg. 3 L3-8   bucket = Hash(key[|nonce]) mod N | bucket ids, cnts[b] += 1
  val A1_OSORT = 3          // Alg. 1 L3     OSort(P, (bucket, valid, key))   | sort (is_dummy, partid, key, is_valid)
  val A1_POS_PAD = 4        // Alg. 1 L4-10  locations in buckets, padding    | calc() padding, fillers
  val A1_ODISTRIBUTE = 5    // Alg. 1 L11-12 ODistribute(P, pos), chunks      | (none: the sort places the records)
  val S2_OMERGE = 6         // Sec. 4.4 stage 2: OMerge of the received buckets | SortHelper::new_with
  val S2_SCAN = 7           // Sec. 4.4 stage 2: aggregation scan             | scan with merge_combiners
  val A2_OLOCALFILTER = 8   // Alg. 2        OLocalFilter                     | obliv_local_filter
  val NUM_STEPS = 9
  val STEP_NAMES: Array[String] = Array("A3-L1", "A3-L2", "A3-L3..8", "A1-L3", "A1-L4..10", "A1-L11..12",
                                        "S2-OMERGE", "S2-SCAN", "A2")
}
