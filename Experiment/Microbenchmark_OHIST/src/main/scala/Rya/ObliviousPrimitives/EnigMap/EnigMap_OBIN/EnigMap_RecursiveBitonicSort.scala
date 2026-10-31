package Rya

/**
 * Arbitrary-length bitonic network for EnigMap's structure-of-arrays records.
 *
 * The recursion and compare-pair schedule follow RecursiveBitonicSort from
 * Microbenchmark_OALLOC. Unlike the padded EnigMap_BitonicSort, this sorter
 * compares only the original array length and allocates no power-of-two-sized
 * copies. The cmpType comparator is shared with EnigMap_OSORT so both EnigMap
 * ordering modes retain exactly the same lexicographic key semantics.
 */
object EnigMap_RecursiveBitonicSort {
  private final val MERGE_BLOCK = 1 << 14

  def sort(
      nodes: Array[ORAMNode],
      gs: Array[Int],
      isFillers: Array[Boolean],
      isDummies: Array[Boolean],
      priorities: Array[Int],
      tags: Array[Int],
      cmpType: Int
  ): Unit = {
    val n = nodes.length
    require(gs.length == n && isFillers.length == n && isDummies.length == n &&
      priorities.length == n && tags.length == n,
      "EnigMap_RecursiveBitonicSort: parallel arrays differ in length")
    if (n > 1) sortRange(nodes, gs, isFillers, isDummies, priorities, tags, 0, n, asc = true, cmpType = cmpType)
  }

  // The unequal halves are intentional: this is the arbitrary-length
  // bitonic construction from OALLOC's RecursiveBitonicSort.
  private def sortRange(
      nodes: Array[ORAMNode], gs: Array[Int], isFillers: Array[Boolean],
      isDummies: Array[Boolean], priorities: Array[Int], tags: Array[Int],
      lo: Int, n: Int, asc: Boolean, cmpType: Int
  ): Unit = {
    if (n > 1) {
      val m = n >>> 1
      sortRange(nodes, gs, isFillers, isDummies, priorities, tags, lo, m, !asc, cmpType)
      sortRange(nodes, gs, isFillers, isDummies, priorities, tags, lo + m, n - m, asc, cmpType)
      mergeRange(nodes, gs, isFillers, isDummies, priorities, tags, lo, n, asc, cmpType)
    }
  }

  private def mergeRange(
      nodes: Array[ORAMNode], gs: Array[Int], isFillers: Array[Boolean],
      isDummies: Array[Boolean], priorities: Array[Int], tags: Array[Int],
      lo: Int, n: Int, asc: Boolean, cmpType: Int
  ): Unit = {
    if (n > 1) {
      if ((n & (n - 1)) == 0 && n <= MERGE_BLOCK) {
        mergePowerOfTwo(nodes, gs, isFillers, isDummies, priorities, tags, lo, n, asc, cmpType)
      } else {
        val m = Integer.highestOneBit(n - 1) // largest power of two strictly below n
        val end = lo + n - m
        var i = lo
        while (i < end) {
          compareExchange(nodes, gs, isFillers, isDummies, priorities, tags, i, i + m, asc, cmpType)
          i += 1
        }
        mergeRange(nodes, gs, isFillers, isDummies, priorities, tags, lo, m, asc, cmpType)
        mergeRange(nodes, gs, isFillers, isDummies, priorities, tags, lo + m, n - m, asc, cmpType)
      }
    }
  }

  // This loop is the same compare-exchange order as recursive merge, but avoids
  // recursive calls for small power-of-two blocks.
  private def mergePowerOfTwo(
      nodes: Array[ORAMNode], gs: Array[Int], isFillers: Array[Boolean],
      isDummies: Array[Boolean], priorities: Array[Int], tags: Array[Int],
      lo: Int, n: Int, asc: Boolean, cmpType: Int
  ): Unit = {
    var stride = n >>> 1
    while (stride > 0) {
      var block = lo
      while (block < lo + n) {
        var i = block
        val end = block + stride
        while (i < end) {
          compareExchange(nodes, gs, isFillers, isDummies, priorities, tags, i, i + stride, asc, cmpType)
          i += 1
        }
        block += stride << 1
      }
      stride >>>= 1
    }
  }

  @inline private def compareExchange(
      nodes: Array[ORAMNode], gs: Array[Int], isFillers: Array[Boolean],
      isDummies: Array[Boolean], priorities: Array[Int], tags: Array[Int],
      i: Int, j: Int, asc: Boolean, cmpType: Int
  ): Unit = {
    val comparison = EnigMap_OSORT.compare(gs, isFillers, priorities, tags, i, j, cmpType)
    val shouldSwap = if (asc) comparison > 0 else comparison < 0
    if (shouldSwap) {
      var tmpNode = nodes(i); nodes(i) = nodes(j); nodes(j) = tmpNode
      var tmpInt = gs(i); gs(i) = gs(j); gs(j) = tmpInt
      var tmpBool = isFillers(i); isFillers(i) = isFillers(j); isFillers(j) = tmpBool
      tmpBool = isDummies(i); isDummies(i) = isDummies(j); isDummies(j) = tmpBool
      tmpInt = priorities(i); priorities(i) = priorities(j); priorities(j) = tmpInt
      tmpInt = tags(i); tags(i) = tags(j); tags(j) = tmpInt
    }
  }
}
