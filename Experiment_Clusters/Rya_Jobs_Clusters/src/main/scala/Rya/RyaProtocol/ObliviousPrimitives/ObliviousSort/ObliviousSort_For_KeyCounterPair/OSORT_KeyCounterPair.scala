package Rya

object OSORT_KeyCounterPair {

  // --- Oblivious Sort (3 options: bitonic, bucket, and bucket_strict) ---
  def runOSORT(Data: Array[Long]): Array[Long] = {
    val algo = sys.props.getOrElse("OSORT_ALGO", "bitonic").toLowerCase
    
    // Automatically setting Z for Bucket Oblivious Sort based on the CCS'20 paper.
    // The paper proves that Z is a statistical security parameter. 
    // Setting Z=512 ensures an overflow failure probability of e^-85 (e^(Z/6)) for most reasonable values of N.
    val Z = 512  
  
    if (algo == "bitonic") {
      // Bitonic Sort
      if (RecursiveBitonicSort.enabled) RecursiveBitonicSort.sort(Data)
      else
      BitonicSort_KeyCounterPair.sort(Data)
    } else if (algo == "bucket") {
      // Bucket Oblivious Sort where the final step Butterfly Network are assumed to be done locally
      BucketObliviousSort_KeyCounterPair.sort(Data, Z)
    } else {
      // Strict Bucket Oblivious Sort where the final step of Butterfly Network
      // ultilizing Oblivious Compaction and Oblivious Shuffle to avoid "local computation"
      BucketObliviousSort_Strict_KeyCounterPair.sort(Data, Z)
    }
    
    Data
  }
}
