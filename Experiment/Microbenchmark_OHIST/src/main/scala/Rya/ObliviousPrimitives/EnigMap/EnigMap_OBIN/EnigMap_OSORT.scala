package Rya

object EnigMap_OSORT {

  // >>> MODIFIED: [FLATTEN OPTIMIZATION] Pure primitive array value comparison. Zero objects, zero closures.
  @inline def compare(gs: Array[Int], isFillers: Array[Boolean], priorities: Array[Int], tags: Array[Int], i: Int, j: Int, cmpType: Int): Int = {
    if (cmpType == 1) {
      val gDiff = gs(i) - gs(j)
      if (gDiff != 0) gDiff else priorities(j) - priorities(i) // Note: descending
    } else {
      val tDiff = tags(i) - tags(j)
      if (tDiff != 0) {
        tDiff
      } else if (tags(i) == 1) {
        // Tag 1 (Overflow): REAL nodes (isFiller=false) BEFORE Fillers (isFiller=true)
        val iF = if (isFillers(i)) 1 else 0
        val jF = if (isFillers(j)) 1 else 0
        val fDiff = iF - jF
        if (fDiff != 0) fDiff else gs(i) - gs(j)
      } else {
        gs(i) - gs(j)
      }
    }
  }

  // --- Oblivious Sort Dispatcher ---
  // >>> MODIFIED: [FLATTEN OPTIMIZATION] Uses the 6 parallel arrays layout
  def run(nodes: Array[ORAMNode], gs: Array[Int], isFillers: Array[Boolean], isDummies: Array[Boolean], priorities: Array[Int], tags: Array[Int], cmpType: Int): Unit = {
    // When explicitly selected, the EnigMap version controls every OBIN sort
    // invocation (both cmpType=1 and cmpType=2), independent of OHIST's OSORT_ALGO.
    // This keeps the EnigMap comparison scoped to padded vs arbitrary-length bitonic.
    val bitonicVersion = sys.props.getOrElse("BITONIC_VERSION", "").trim.toLowerCase
    if (bitonicVersion == "recursive") {
      EnigMap_RecursiveBitonicSort.sort(nodes, gs, isFillers, isDummies, priorities, tags, cmpType)
      return
    } else if (bitonicVersion == "padded") {
      EnigMap_BitonicSort.sort(nodes, gs, isFillers, isDummies, priorities, tags, cmpType)
      return
    } else if (bitonicVersion.nonEmpty) {
      throw new IllegalArgumentException(
        s"BITONIC_VERSION must be 'recursive' or 'padded' for EnigMap (got '$bitonicVersion')")
    }

    val algo = sys.props.getOrElse("OSORT_ALGO", "bitonic").toLowerCase
    
    // Automatically setting Z for Bucket Oblivious Sort based on the CCS'20 paper.
    val Z = 512  
  
    if (algo == "bitonic") {
      // Bitonic Sort
      EnigMap_BitonicSort.sort(nodes, gs, isFillers, isDummies, priorities, tags, cmpType)
    } else if (algo == "bucket") {
      // Bucket Oblivious Sort
      EnigMap_BucketObliviousSort.sort(nodes, gs, isFillers, isDummies, priorities, tags, Z, cmpType)
    } else {
      // Strict Bucket Oblivious Sort
      EnigMap_BucketObliviousSort_Strict.sort(nodes, gs, isFillers, isDummies, priorities, tags, Z, cmpType)
    }
  }
}
