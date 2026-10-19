package SortAlignVsSODASparkClusters

object ReverseOCompact {
  
  def run(D: Array[Long], n: Int): Unit = {
    val algo = sys.props.getOrElse("OCOMPACT_ALGO", "orcompact").toLowerCase
    
    if (algo == "tight") {
      // Reverses Goodrich's TightCompact (Butterfly Network)
      ReverseTightCompact.run(D, n)
    } else {
      // Reverses Sasy's ORCOMPACT (Recursive Divide and Conquer)
      ReverseORCOMPACT.run(D, 0, n)
    }
  }
}
