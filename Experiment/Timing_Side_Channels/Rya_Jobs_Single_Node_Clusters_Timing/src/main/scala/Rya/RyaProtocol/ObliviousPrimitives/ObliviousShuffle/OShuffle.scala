package Rya

object OShuffle {
  
  def run(D: Array[Int], start: Int, n: Int): Unit = {
    // Read the shuffle algorithm from system properties, default to "orshuffle"
    val shuffleAlgo = sys.props.getOrElse("OSHUFFLE_ALGO", "orshuffle").toLowerCase
    
    if (shuffleAlgo == "bitonic") {
      BitonicShuffle.run(D, start, n)
    } else if (shuffleAlgo == "orshuffle") {
      ORSHUFFLE.run(D, start, n)
    } else {
      println(s"[Warning] Unknown SHUFFLE_ALGO '$shuffleAlgo'. Falling back to 'orshuffle'.")
      ORSHUFFLE.run(D, start, n)
    }
  }
}
