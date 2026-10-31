package Rya

/**
 * Node structure for the Oblivious AVL Tree (O-Tree).
 * Translated from otree/node.hpp.
 * Stripped out dynamic balancing properties (Dir_t balance) since we only use Static Batch Initialization.
 */
case class ORAMNode(
    var id: Int,             // Node's unique identifier (Address in ORAM)
    var key: Int,            // Search key (K)
    var value: Int,          // Stored value (V)
    var pos: Int,            // Current leaf position in Path ORAM
    var leftId: Int,         // ID of the left child (child[0].address)
    var leftPos: Int,        // Position of the left child (child[0].position)
    var rightId: Int,        // ID of the right child (child[1].address)
    var rightPos: Int,       // Position of the right child (child[1].position)
    var balance: Int,        // Needed for Insert Rebalancing
    var isDummy: Boolean     // Dummy flag
)

object ORAMNode {
  def createDummy(): ORAMNode = {
    ORAMNode(-1, -1, -1, -1, -1, -1, -1, -1, EnigMap.B_BALANCED, isDummy = true)
  }
}

/**
 * Path ORAM Implementation with Batch Loading support.
 * Implements the core 'access' logic used for queries.
 */
// [PAGE SIZE DYNAMIC CONFIG] Added pageSize parameter with default 4096
class PathORAM(val N: Int, val Z: Int = 4, val pageSize: Int = 4096) {
  val L = EnigMap.ceilLog2(N)
  val numBuckets = (1 << (L + 1)) - 1
  
  //[PAGE SIZE DYNAMIC CONFIG] Compute L_page based on the requested physical pageSize
  val L_page: Int = EnigMap.calculateOptimalLPage(pageSize, Z)
  
  // Physical storage: an array of buckets
  private var tree: Array[Array[ORAMNode]] = Array.fill(numBuckets)(Array.fill(Z)(ORAMNode.createDummy()))
  var stash: Array[ORAMNode] = new Array[ORAMNode](2048)
  var stashCount: Int = 0

  // Free Block Allocator for Dynamic Inserts
  var nextFreeBlockId = N
  
  def allocNode(newPos: Int): ORAMNode = {
    val n = ORAMNode.createDummy()
    n.id = nextFreeBlockId
    nextFreeBlockId += 1
    n.pos = newPos
    n.isDummy = false
    n
  }
  
  // [STAGE: Stash Insertion]
  def insertNewNode(node: ORAMNode): Unit = {
    // Manual array doubling to avoid ArrayBuffer overhead]
    if (stashCount == stash.length) {
      val newStash = new Array[ORAMNode](stash.length * 2)
      System.arraycopy(stash, 0, newStash, 0, stash.length)
      stash = newStash
    }
    stash(stashCount) = node.copy()
    stashCount += 1
  }

  // Used by Warmup Initialization to bulk-load an entire level at once
  def loadLevel(depth: Int, levelData: Array[ORAMNode]): Unit = {
    val numBucketsInLevel = 1 << depth
    for (b <- 0 until numBucketsInLevel) {
      val bucketIdx = EnigMap.getArrIndex(L, b << (L - depth), depth, L_page)
      for (z <- 0 until Z) {
        tree(bucketIdx)(z) = levelData(b * Z + z)
      }
    }
  }
  
  def readAndRemap(id: Int, oldPos: Int, newPos: Int): ORAMNode = {
    // Security limitation: this reference implementation branches on dummy/match
    // state and scans only stashCount entries. It is not strongly oblivious against
    // an observer of instruction traces or enclave-internal memory accesses.
    for (depth <- 0 to L) {
      val idx = EnigMap.getArrIndex(L, oldPos, depth, L_page)
      tree(idx).foreach(n => if (!n.isDummy) insertNewNode(n))
      tree(idx) = Array.fill(Z)(ORAMNode.createDummy())
    }
    var target = ORAMNode.createDummy()
    // [OPTIMIZATION: Iterate over valid count instead of ArrayBuffer indices]
    for (i <- 0 until stashCount) {
      val isMatch = if (!stash(i).isDummy && stash(i).id == id) 1 else 0
      if (isMatch == 1) {
        target = stash(i).copy()
        target.pos = newPos
        stash(i).pos = newPos // Remap in stash immediately
      }
    }
    target
  }
  
  def writeAndEvict(oldPos: Int, modifiedNode: ORAMNode): Unit = {
    // Security limitation: stashCount, match/intersection branches, and the number
    // of writes depend on the current stash contents. A fixed-capacity oblivious
    // stash implementation is required for the paper's strong-obliviousness model.
    // 1. Update the modified parent node in stash
    if (!modifiedNode.isDummy) {
      var found = false
      for (i <- 0 until stashCount) {
        if (!stash(i).isDummy && stash(i).id == modifiedNode.id) {
          stash(i) = modifiedNode.copy()
          found = true
        }
      }
      // If it was newly allocated, it might not be in stash yet
      if (!found) insertNewNode(modifiedNode)
    }
    
    for (depth <- L to 0 by -1) {
      val idx = EnigMap.getArrIndex(L, oldPos, depth, L_page)
      var count = 0
      val newBucket = Array.fill(Z)(ORAMNode.createDummy())
      
      for (j <- 0 until stashCount if count < Z) {
        if (!stash(j).isDummy && EnigMap.pathsIntercept(L, stash(j).pos, oldPos, depth)) {
          newBucket(count) = stash(j)
          stash(j) = ORAMNode.createDummy()
          count += 1
        }
      }
      tree(idx) = newBucket
    }
    
    // In-place stash compaction! Replaces the extremely expensive stash.filterNot(_.isDummy)
    var writeIdx = 0
    for (i <- 0 until stashCount) {
      if (stash(i) != null && !stash(i).isDummy) {
        stash(writeIdx) = stash(i)
        writeIdx += 1
      }
    }
    // Explicitly nullify trailing elements to assist JVM GC
    for (i <- writeIdx until stashCount) stash(i) = null
    stashCount = writeIdx
  }
  
  // [STAGE: Memory Deallocation] - Nullify heavy arrays to assist Garbage Collector
  def free(): Unit = {
    if (tree != null) {
      for (i <- tree.indices) tree(i) = null
      tree = null // >>> GC OPTIMIZATION: Disconnect array root
    }
    if (stash != null) {
      for (i <- stash.indices) stash(i) = null
      stash = null // >>> GC OPTIMIZATION: Disconnect array root
    }
    stashCount = 0
  }
}
