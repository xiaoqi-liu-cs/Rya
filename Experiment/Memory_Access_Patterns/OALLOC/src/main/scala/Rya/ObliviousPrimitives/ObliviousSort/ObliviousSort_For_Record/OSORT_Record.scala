package Rya

object OSORT_Record {

  // --- Oblivious Sort (3 options: bitonic, bucket, and bucket_strict) ---
  // Flattened Struct of Arrays (SoA)
  // Sort based on meta, oSwap records.
  def runOSORT(meta: Array[Long], records: Array[Array[String]]): Unit = {
    val algo = sys.props.getOrElse("OSORT_ALGO", "bitonic").toLowerCase
    val Z = 512
  
    if (algo == "bitonic") {
      // Bitonic Sort
      // BITONIC_VERSION option - recursive bitonic sort on arbitrary sizes (both arms of the benchmark sort here)
      if (RecursiveBitonicSort.enabled) RecursiveBitonicSort.sort(meta, records) else
      BitonicSort_Record.sort(meta, records)
    } else if (algo == "bucket") {
      // Bucket Oblivious Sort where the final step Butterfly Network are assumed to be done locally
      BucketObliviousSort_Record.sort(meta, records, Z)
    } else {
      // Strict Bucket Oblivious Sort where the final step of Butterfly Network
      // ultilizing Oblivious Compaction and Oblivious Shuffle to avoid "local computation"
      BucketObliviousSort_Strict_Record.sort(meta, records, Z)
    }
  }
}
