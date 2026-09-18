package Opaque

object OCompact_Record {

  def run(D: Array[Long], records: Array[Array[String]], M: Array[Int], n: Int): Unit = {
    val algo = sys.props.getOrElse("OCOMPACT_ALGO", "orcompact").toLowerCase
    
    if (algo == "tight") {
      // Goodrich's Butterfly TightCompact
      TightCompact_Record.run(D, records, n, M)
    } else {
      // Sasy's Recursive ORCompact
      ORCOMPACT_Record.run(D, records, M, 0, n)
    }
  }

  def run(D: Array[Long], records: Array[Array[Byte]], M: Array[Int], n: Int): Unit = {
    val algo = sys.props.getOrElse("OCOMPACT_ALGO", "orcompact").toLowerCase
    
    if (algo == "tight") {
      // Goodrich's Butterfly TightCompact
      TightCompact_Record.run(D, records, n, M)
    } else {
      // Sasy's Recursive ORCompact
      ORCOMPACT_Record.run(D, records, M, 0, n)
    }
  }
}
