package Rya
  
// Element used ONLY in Oblivious Bucket Sort.
case class Element(value: Int, randomKey: Int, isDummy: Boolean)

object Element {
  def createReal(value: Int, maxBuckets: Int): Element = {
    val key = scala.util.Random.nextInt(maxBuckets)
    Element(value, key, isDummy = false)
  }

  def createDummy(): Element = {
    // Used -1 to represent DUMMY instead of "DUMMY"
    Element(-1, -1, isDummy = true)
  }
}
