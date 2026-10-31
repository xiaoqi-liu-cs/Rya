package Rya

class EnigMap(var rawData: Array[(Int, Int)], Z: Int, maxCapacity: Int, pageSize: Int = 4096) {
  
  // Added +1 to dataSize to accommodate the Super-Root Sentinel Node
  // This prevents the AVL tree from detaching its root pointer during top-level rotations.
  // Must be a power of 2
  val dataSize = 1 << EnigMap.ceilLog2(maxCapacity) // >>> MODIFIED: EnigMapUtils changed to EnigMap
  
  // [PAGE SIZE DYNAMIC CONFIG] Pass pageSize down to the physical ORAM layer
  val oram = new PathORAM(dataSize, Z, pageSize)
  val tree = new EnigMapTree(oram, maxCapacity)

  def initialize(): Unit = {
    println(s"       Max Capacity of EnigMap = ceilLog2(N + queryCount) = $dataSize")
    
    // ============================================================================================
    // [STAGE: Pre-Initialization Sort] 
    // 1. SORT Key-Value Pairs based on Key (Stage 1 Prep)
    // The paper explicitly states that the initial array is not secret.
    // We MUST use a standard, non-oblivious sort here to save massive O(N log^2 N) overhead.
    var sortedData = rawData.sortBy(_._1)
    // [GC OPTIMIZATION] Sever the internal reference to rawData after using it!
    this.rawData = null
    
    // ============================================================================================
    // [STAGE: Logical AVL Tree Construction]
    // 2. BUILD LOGICAL TREE (Stage 1)
    val nodes = tree.buildFromSorted(sortedData)
    
    // Free massive logical data array before entering memory-intensive Stage 2
    sortedData = null

    // ============================================================================================
    // [STAGE: External Memory Oblivious Loading]
    // 3. WARMUP INITIALIZATION (Stage 2)
    warmupInitialization(nodes, oram)
  }
  // ============================================================================================
  
  
  // ============================================================================================
  // [STAGE: Memory Deallocation] - Propagate the free command to the underlying structures
  def free(): Unit = {
    if (oram != null) oram.free()
    // tree doesn't hold massive arrays itself, but we can clear it if needed
  }
  // ============================================================================================
  
  
  // ============================================================================================
  def warmupInitialization(nodes: Array[ORAMNode], oram: PathORAM): Unit = {
    val N = nodes.length
    
    // [FLATTEN OPTIMIZATION] Replaced Y object array with parallel tracking arrays
    var nodesY = new Array[ORAMNode](N)
    var isDummiesY = new Array[Boolean](N)
    
    // 1. Prepare arrays (All nodes with their assigned random pos)
    for (i <- 0 until N) {
      nodesY(i) = nodes(i)
      isDummiesY(i) = false
    }

    val cutoffLevel = math.max(0, (oram.L / 3.0).toInt)

    for (l <- oram.L to cutoffLevel by -1) {
      val numBucketsInLevel = 1 << l
      val currentLen = nodesY.length
      
      val gsY = new Array[Int](currentLen)
      
      for (i <- 0 until currentLen) {
        if (!isDummiesY(i)) {
          gsY(i) = EnigMap.getBucketInLevel(oram.L, nodesY(i).pos, l) // >>> MODIFIED: EnigMapUtils -> EnigMap
        } else {
          gsY(i) = Int.MaxValue
        }
      }

      val (levelBuckets, remainNodes, remainIsDummies) = EnigMap_OBIN.runOBINForEnigMap(nodesY, isDummiesY, gsY, numBucketsInLevel, oram.Z)
      
      oram.loadLevel(l, levelBuckets)
      
      val halfLen = remainNodes.length / 2
      val nextNodesY = new Array[ORAMNode](halfLen)
      val nextIsDummiesY = new Array[Boolean](halfLen)
      System.arraycopy(remainNodes, 0, nextNodesY, 0, halfLen)
      System.arraycopy(remainIsDummies, 0, nextIsDummiesY, 0, halfLen)
      
      nodesY = nextNodesY
      isDummiesY = nextIsDummiesY
    }
    
    // 3. For the remaining smaller levels (top 1/3 of the tree), use naive linear scan
    for (l <- (cutoffLevel - 1) to 0 by -1) {
      val numBucketsInLevel = 1 << l
      val levelBuckets = new Array[ORAMNode](numBucketsInLevel * oram.Z)
      for (i <- levelBuckets.indices) levelBuckets(i) = ORAMNode.createDummy()

      for (b <- 0 until numBucketsInLevel) {
        for (z <- 0 until oram.Z) {
          
          var alreadyPlaced = 0
          var selectedNode = ORAMNode.createDummy()
          
          for (yIdx <- 0 until nodesY.length) {
            val nodeY = nodesY(yIdx)
            val isDummyY = isDummiesY(yIdx)
            
            val isReal = if (!isDummyY) 1 else 0
            val targetBucket = EnigMap.getBucketInLevel(oram.L, nodeY.pos, l) // >>> MODIFIED: EnigMapUtils -> EnigMap
            
            val isMatch = if (isReal == 1 && targetBucket == b) 1 else 0
            val takeThis = if (isMatch == 1 && alreadyPlaced == 0) 1 else 0

            // >>> MODIFIED: Block below changed EnigMapUtils to EnigMap
            selectedNode.id       = EnigMap.cMove(takeThis, selectedNode.id, nodeY.id)
            selectedNode.key      = EnigMap.cMove(takeThis, selectedNode.key, nodeY.key)
            selectedNode.value    = EnigMap.cMove(takeThis, selectedNode.value, nodeY.value)
            selectedNode.pos      = EnigMap.cMove(takeThis, selectedNode.pos, nodeY.pos)
            selectedNode.leftId   = EnigMap.cMove(takeThis, selectedNode.leftId, nodeY.leftId)
            selectedNode.leftPos  = EnigMap.cMove(takeThis, selectedNode.leftPos, nodeY.leftPos)
            selectedNode.rightId  = EnigMap.cMove(takeThis, selectedNode.rightId, nodeY.rightId)
            selectedNode.rightPos = EnigMap.cMove(takeThis, selectedNode.rightPos, nodeY.rightPos)
            selectedNode.balance  = EnigMap.cMove(takeThis, selectedNode.balance, nodeY.balance)
            selectedNode.isDummy  = EnigMap.cMoveBool(takeThis, selectedNode.isDummy, nodeY.isDummy)
            
            // [FLATTEN OPTIMIZATION] Update the primitive array
            isDummiesY(yIdx) = EnigMap.cMoveBool(takeThis, isDummyY, true)
            alreadyPlaced = EnigMap.cMove(takeThis, alreadyPlaced, 1)
          }
          levelBuckets(b * oram.Z + z) = selectedNode
        }
      }
      oram.loadLevel(l, levelBuckets)
    }

    for (i <- 0 until nodesY.length) {
      if (!isDummiesY(i)) oram.insertNewNode(nodesY(i))
    }
    
    nodesY = null
    isDummiesY = null
  }
}


// ============================================================================================
// ============================================================================================
// This object holds static utility functions and constants.
object EnigMap {

  // ORAM leaf remapping requires unpredictable, uniform randomness. java.util.Random
  // / scala.util.Random is not suitable for that purpose.
  private val oramRandom = new java.security.SecureRandom()

  @inline def randomInt(bound: Int): Int = oramRandom.nextInt(bound)

  // AVL Tree Balance Constants
  val B_LEFT = 0
  val B_RIGHT = 1
  val B_BALANCED = 2

  // --- Oblivious CMOV (Conditional Move) ---
  // If cond == 1, returns b, else returns a. Done without 'if' in logic.
  @inline def cMove(cond: Int, a: Int, b: Int): Int = {
    val mask = -cond // if 1 => 0xFFFFFFFF, if 0 => 0x00000000
    (a & ~mask) | (b & mask)
  }

  // Integer-only predicates for key-dependent decisions in the search loop.
  // These avoid source-level if/else branches; the JVM still needs machine-code
  // inspection before making a constant-time claim.
  @inline def ctEq(a: Int, b: Int): Int = {
    val diff = a ^ b
    1 ^ ((diff | -diff) >>> 31)
  }

  @inline def ctLt(a: Int, b: Int): Int =
    (((a.toLong - b.toLong) >> 63) & 1L).toInt

  @inline def ctGt(a: Int, b: Int): Int = ctLt(b, a)

  @inline def cMoveBool(cond: Int, a: Boolean, b: Boolean): Boolean = {
    cMove(cond, if (a) 1 else 0, if (b) 1 else 0) == 1
  }

  // [PAGE SIZE DYNAMIC CONFIG]
  // [STAGE: L_page Dynamic Calculation] - Calculates the optimal subtree height to fit perfectly into the requested OS PageSize.
  // 9 Ints (36B) + 1 Boolean (1B) + Object Header (~16B) + Padding ≈ 64 Bytes per Node.
  val NODE_SIZE_BYTES = 64

  def calculateOptimalLPage(targetPageSizeBytes: Int, Z: Int): Int = {
    val bucketSizeBytes = Z * NODE_SIZE_BYTES
    val maxBucketsPerPage = targetPageSizeBytes / bucketSizeBytes
    
    // Safeguard: If the page size is absurdly small, we fall back to L_page = 1 (Standard Heap Layout)
    if (maxBucketsPerPage <= 0) return 1 
    
    // Inverse formula: 2^(L_page) - 1 <= maxBucketsPerPage  ==> L_page <= log2(maxBucketsPerPage + 1)
    val optimalLPage = (math.log(maxBucketsPerPage + 1) / math.log(2)).toInt
    math.max(1, optimalLPage)
  }

  // --- Locality-Friendly Page Indexing ---
  // Packs subtrees of height L_page into a single physical page.
  // This minimizes Page Swaps to O(log_B N).
  def getArrIndex(L: Int, pos: Int, depth: Int, L_page: Int): Int = {
    val pageLayer = depth / L_page
    val depthInPage = depth % L_page
    val prevLayersTotalNodes = (1 << (pageLayer * L_page)) - 1
    val blockIndex = pos >>> (L - (pageLayer * L_page))
   
    val remainingDepths = Math.min(L_page, L - (pageLayer * L_page) + 1)
    val nodesPerBlockThisLayer = (1 << remainingDepths) - 1
    
    val baseOffset = prevLayersTotalNodes + (blockIndex * nodesPerBlockThisLayer)
    val intraBlockOffset = (1 << depthInPage) - 1 + ((pos >>> (L - depth)) & ((1 << depthInPage) - 1))
    
    baseOffset + intraBlockOffset
  }

  def ceilLog2(n: Int): Int = {
    if (n <= 1) 0 else 32 - Integer.numberOfLeadingZeros(n - 1)
  }

  def pathsIntercept(L: Int, pos1: Int, pos2: Int, depth: Int): Boolean = {
    if (depth == 0) true
    else (pos1 >>> (L - depth)) == (pos2 >>> (L - depth))
  }

  // Helper to calculate the bucket index on level `depth` given a leaf `pos`]
  def getBucketInLevel(L: Int, pos: Int, depth: Int): Int = {
    pos >>> (L - depth)
  }
}
