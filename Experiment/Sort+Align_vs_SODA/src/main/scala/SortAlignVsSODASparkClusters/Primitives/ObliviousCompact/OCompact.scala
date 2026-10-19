package SortAlignVsSODASparkClusters

object OCompact {

  def run(D: Array[Long], M: Array[Int], n: Int): Unit = {
    val algo = sys.props.getOrElse("OCOMPACT_ALGO", "orcompact").toLowerCase
    
    if (algo == "tight") {
      // Goodrich's Butterfly TightCompact
      TightCompact.run(D, n, M)
    } else {
      // Sasy's Recursive ORCompact
      ORCOMPACT.run(D, M, 0, n)
    }
  }
}
