package Rya

object OSORT_OBIN {

  // Pure primitive array value comparison. Zero objects, zero closures.]
  @inline def compare(gs: Array[Int], priorities: Array[Int], tags: Array[Int], i: Int, j: Int, cmpType: Int): Int = {
    if (cmpType == 1) {
      if (gs(i) != gs(j)) Integer.compare(gs(i), gs(j))
      else Integer.compare(priorities(j), priorities(i)) // Note: descending
    } else {
      if (tags(i) != tags(j)) Integer.compare(tags(i), tags(j))
      else Integer.compare(gs(i), gs(j))
    }
  }

  // --- Oblivious Sort (3 options: bitonic, bucket, and bucket_strict) ---
  // [OPTIMIZATION: Changed cmp parameter from a lambda to a simple primitive cmpType flag]
  def runOSORT_OBIN(keys: Array[Int], counts: Array[Int], gs: Array[Int], priorities: Array[Int], tags: Array[Int], cmpType: Int): Unit = {
    val algo = sys.props.getOrElse("OSORT_ALGO", "bitonic").toLowerCase
    
    // Automatically setting Z for Bucket Oblivious Sort based on the CCS'20 paper.
    // The paper proves that Z is a statistical security parameter. 
    // Setting Z=512 ensures an overflow failure probability of e^-85 (e^(Z/6)) for most reasonable values of N.
    val Z = 512  
  
    if (algo == "bitonic") {
      // Bitonic Sort
      BitonicSort_OBIN.sort(keys, counts, gs, priorities, tags, cmpType)
    } else if (algo == "bucket") {
      // Bucket Oblivious Sort where the final step Butterfly Network are assumed to be done locally
      BucketObliviousSort_OBIN.sort(keys, counts, gs, priorities, tags, Z, cmpType)
    } else {
      // Strict Bucket Oblivious Sort where the final step of Butterfly Network
      // ultilizing Oblivious Compaction and Oblivious Shuffle to avoid "local computation"
      BucketObliviousSort_Strict_OBIN.sort(keys, counts, gs, priorities, tags, Z, cmpType)
    }
  }
}
