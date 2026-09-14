package Opaque

// NOT USED BY THE OPAQUE BASELINE.
//
// Oblivious compaction is Rya's replacement for the second oblivious sort in stage 5 of Opaque's
// sort-merge join, and Rya reports that substitution as one of its own contributions. The Opaque
// arm therefore performs the second OSORT instead (see OpaqueJobsFunctions, deviation D8), and this file
// is kept only so the substitution can be A/B tested against the baseline.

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
}
