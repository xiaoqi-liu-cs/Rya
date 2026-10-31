package Rya

class EnigMapTree(val oram: PathORAM, val nodeCount: Int) {
  
  // [STAGE: Tree Constraints Setup] - Configures a public upper bound for AVL tree depth.
  // Every query performs this many logical steps. This hides early termination in
  // the abstract query count, but does not by itself guarantee strong obliviousness.
  // We add +1000 to safely accommodate future dynamic insertions without dynamically recalculating the depth (which would leak information).
  val MAX_SEARCH_STEPS: Int = (1.44 * EnigMap.ceilLog2(nodeCount + 2)).toInt + 2
  
  var rootId: Int = -1
  var rootPos: Int = -1

  // [STAGE: Global Dummy Sink] - A randomized sink position to maintain oblivious path access rhythms when traversing fake nodes.
  var fakePos: Int = EnigMap.randomInt(1 << oram.L)

  def buildFromSorted(sortedData: Array[(Int, Int)]): Array[ORAMNode] = {
    // [STAGE: Static AVL Construction] - Recursively builds a perfectly balanced logical AVL tree from the initial sorted dataset.
    val result = new Array[ORAMNode](sortedData.length + 1)
    val numLeaves = 1 << oram.L

    def recurse(l: Int, r: Int): (Int, Int, Int) = {
      if (l > r) return (-1, fakePos, 0) 
      
      val mid = l + (r - l) / 2
      val (lId, lPos, lHeight) = recurse(l, mid - 1)
      val (rId, rPos, rHeight) = recurse(mid + 1, r)
      
      var trueBalance = EnigMap.B_BALANCED
      if (rHeight > lHeight) trueBalance = EnigMap.B_RIGHT
      else if (lHeight > rHeight) trueBalance = EnigMap.B_LEFT

      val myPos = EnigMap.randomInt(numLeaves)
      result(mid) = ORAMNode(mid, sortedData(mid)._1, sortedData(mid)._2, myPos, lId, lPos, rId, rPos, trueBalance, false)

      (mid, myPos, 1 + math.max(lHeight, rHeight))
    }

    val (id, pos, _) = recurse(0, sortedData.length - 1)
    
    // [STAGE: Super-Root Sentinel Setup] - Creates an absolute root node that never rotates.
    // This anchors the AVL tree and prevents the top-level pointer from being lost during massive root-level Rot3 rebalancing.
    val superRootId = sortedData.length
    val superRootPos = EnigMap.randomInt(numLeaves)
    result(superRootId) = ORAMNode(
      id = superRootId, 
      key = Int.MaxValue,       
      value = -1, 
      pos = superRootPos, 
      leftId = id,              
      leftPos = pos, 
      rightId = -1, 
      rightPos = fakePos,       
      balance = EnigMap.B_BALANCED,
      isDummy = false
    )
    
    rootId = superRootId
    rootPos = superRootPos
    result
  }

  // [STAGE: Search Execution] - Executes a fixed-step search and optional update.
  // Constant-time behavior still depends on PathORAM and the generated JVM code.
  def SearchOrUpdate(targetKey: Int, newValue: Int, isUpdate: Boolean): Int = {
    searchOrUpdate(targetKey, newValue, if (isUpdate) 1 else 0, 0)
  }

  // Return the old value and increment the matching node during the same fixed-step
  // traversal. This fuses histogram lookup and update into one EnigMap operation.
  def SearchAndIncrement(targetKey: Int, delta: Int = 1): Int = {
    require(delta > 0, "delta must be positive")
    searchOrUpdate(targetKey, 0, 2, delta)
  }

  private def searchOrUpdate(targetKey: Int, newValue: Int, updateMode: Int, incrementDelta: Int): Int = {
    var currId = rootId
    var currPos = rootPos
    var foundVal = -1
    val numLeaves = 1 << oram.L

    var nextChildRemapPos = EnigMap.randomInt(numLeaves)
    val newRootPos = nextChildRemapPos

    // The operation mode is public. Keep the update itself branchless inside the traversal.
    val replaceValue = if (updateMode == 1) 1 else 0
    val incrementValue = if (updateMode == 2) 1 else 0

    for (step <- 0 until MAX_SEARCH_STEPS) {
      val currIsMissing = EnigMap.ctEq(currId, -1)
      val oldCurrPos = EnigMap.cMove(currIsMissing, currPos, fakePos)
      val node = oram.readAndRemap(currId, oldCurrPos, nextChildRemapPos)
      
      fakePos = EnigMap.cMove(currIsMissing, fakePos, nextChildRemapPos)
      currPos = EnigMap.cMove(currIsMissing, currPos, nextChildRemapPos)

      // Real EnigMap nodes have nonnegative IDs; dummy nodes use ID -1.
      val isReal = 1 - EnigMap.ctEq(node.id, -1)
      val isMatch = isReal & EnigMap.ctEq(node.key, targetKey)
      
      // 1. Obliviously read the value
      foundVal = EnigMap.cMove(isMatch, foundVal, node.value)
      
      // ========================================================================
      // Always perform the masked write. For increment mode, compute the new
      // value from the node value read on this same ORAM traversal.
      // ========================================================================
      val shouldModify = isMatch & (replaceValue | incrementValue)
      val incrementedValue = node.value + incrementDelta
      val updateValue = EnigMap.cMove(incrementValue, newValue, incrementedValue)
      node.value = EnigMap.cMove(shouldModify, node.value, updateValue)

      val isRight = isReal & EnigMap.ctGt(targetKey, node.key)

      val oldLeftPos = node.leftPos
      val oldRightPos = node.rightPos

      nextChildRemapPos = EnigMap.randomInt(numLeaves)

      node.leftPos = EnigMap.cMove(1 - isRight, node.leftPos, nextChildRemapPos)
      node.rightPos = EnigMap.cMove(isRight, node.rightPos, nextChildRemapPos)

      oram.writeAndEvict(oldCurrPos, node)

      currId = EnigMap.cMove(isRight, node.leftId, node.rightId)
      currPos = EnigMap.cMove(isRight, oldLeftPos, oldRightPos)
      
      currPos = EnigMap.cMove(EnigMap.ctEq(currId, -1), currPos, fakePos)
    }
    
    rootPos = newRootPos
    foundVal
  }
  
  
  // ====================================================================================
  // [Debugging] - Safe Recursive Print without breaking ORAM invariants
  // ====================================================================================
  def RecursivePrint(): Unit = {
    val prefix = "-"
    var newPos = EnigMap.randomInt(1 << oram.L)
    
    val oldRootPos = rootPos
    
    // Read the super-root sentinel
    val currV = oram.readAndRemap(rootId, oldRootPos, newPos)
    rootPos = newPos
    
    newPos = EnigMap.randomInt(1 << oram.L)
    val actualRootId = currV.leftId
    val oldLeftPos = currV.leftPos
    
    // Remap actual root's position
    currV.leftPos = newPos
    oram.writeAndEvict(oldRootPos, currV)
    
    _RecursivePrint(actualRootId, oldLeftPos, newPos, prefix, " > ", EnigMap.B_BALANCED)
    println()
  }

  private def _RecursivePrint(currId: Int, oldPos: Int, newPos: Int, prefix: String, x: String, direction: Int): Int = {
    if (currId == -1) return 0 // Reached Fake Node

    val newPosL = EnigMap.randomInt(1 << oram.L)
    val newPosR = EnigMap.randomInt(1 << oram.L)
    
    // Safely read and remap this node
    val currV = oram.readAndRemap(currId, oldPos, newPos)
    
    val leftId = currV.leftId
    val oldLeftPos = currV.leftPos
    val rightId = currV.rightId
    val oldRightPos = currV.rightPos
    
    // Assign children to new paths
    currV.leftPos = newPosL
    currV.rightPos = newPosR
    
    // Must write back to maintain ORAM integrity
    oram.writeAndEvict(oldPos, currV)

    val l1 = _RecursivePrint(leftId, oldLeftPos, newPosL, prefix + "  " + x.charAt(0), " ,|", 0)
    
    val balChar = currV.balance match {
      case EnigMap.B_LEFT => '/'
      case EnigMap.B_RIGHT => '\\'
      case _ => ':'
    }
    
    println(s"$prefix  ${x.charAt(1)}--+($balChar) ${currV.key} @ $currId, $newPos (${currV.value})")
    
    val l2 = _RecursivePrint(rightId, oldRightPos, newPosR, prefix + "  " + x.charAt(2), "|` ", 1)
    
    // AVL Strict Assertions
    if (l1 > l2) assert(currV.balance == EnigMap.B_LEFT, "Tree balance corrupted: Left heavy")
    if (l1 < l2) assert(currV.balance == EnigMap.B_RIGHT, "Tree balance corrupted: Right heavy")
    if (l1 == l2) assert(currV.balance == EnigMap.B_BALANCED, "Tree balance corrupted: Should be balanced")
    assert(Math.abs(l1 - l2) <= 1, "AVL Height invariant violated!")
    
    1 + Math.max(l1, l2)
  }
  
  
  
  // ====================================================================================
  // OBLIVIOUS INSERTION ENGINE (Double-Pass Rebalancing)
  // ====================================================================================
  case class Addr(var id: Int, var pos: Int)
  
  // [STAGE: CMOV Pointer Primitives] - Branchless conditional moves for address swapping to ensure instruction-trace obliviousness.
  private def cmovAddr(cond: Boolean, target: Addr, source: Addr): Unit = {
    val c = if(cond) 1 else 0
    target.id = EnigMap.cMove(c, target.id, source.id)
    target.pos = EnigMap.cMove(c, target.pos, source.pos)
  }
  
  // Added zero-allocation primitive method to eliminate new Addr() creation inside loops
  private def cmovAddrVal(cond: Boolean, target: Addr, srcId: Int, srcPos: Int): Unit = {
    val c = if(cond) 1 else 0
    target.id = EnigMap.cMove(c, target.id, srcId)
    target.pos = EnigMap.cMove(c, target.pos, srcPos)
  }

  private def cxchgAddr(cond: Boolean, a: Addr, b: Addr): Unit = {
    val c = if(cond) 1 else 0
    val tId = a.id; val tPos = a.pos
    a.id = EnigMap.cMove(c, a.id, b.id)
    a.pos = EnigMap.cMove(c, a.pos, b.pos)
    b.id = EnigMap.cMove(c, b.id, tId)
    b.pos = EnigMap.cMove(c, b.pos, tPos)
  }

  private def ctsetAddr(cond: Boolean, selector: Boolean, target: Addr, leftId: Int, leftPos: Int, rightId: Int, rightPos: Int): Unit = {
    val c = if (cond) 1 else 0
    val sel = if (selector) 1 else 0
    
    val chosenId = EnigMap.cMove(sel, leftId, rightId)
    val chosenPos = EnigMap.cMove(sel, leftPos, rightPos)
    
    target.id = EnigMap.cMove(c, target.id, chosenId)
    target.pos = EnigMap.cMove(c, target.pos, chosenPos)
  }

  // [STAGE: Pointer Assignment (CTSET)] - Strict 1:1 translation of the C++ child assignment macro.
  private def ctsetChild(cond: Boolean, selector: Boolean, node: ORAMNode, isRight: Boolean, leftId: Int, leftPos: Int, rightId: Int, rightPos: Int): Unit = {
    val condition = if (cond) 1 else 0
    val sel = if (selector) 1 else 0 
    
    val chosenId = EnigMap.cMove(sel, leftId, rightId)
    val chosenPos = EnigMap.cMove(sel, leftPos, rightPos)
    
    val setRight = if (isRight) 1 else 0
    val setLeft = 1 - setRight
    
    node.rightId = EnigMap.cMove(condition * setRight, node.rightId, chosenId)
    node.rightPos = EnigMap.cMove(condition * setRight, node.rightPos, chosenPos)
    
    node.leftId = EnigMap.cMove(condition * setLeft, node.leftId, chosenId)
    node.leftPos = EnigMap.cMove(condition * setLeft, node.leftPos, chosenPos)
  }
  
  private def ctsetChild(cond: Boolean, selector: Boolean, node: ORAMNode, isRight: Boolean, l: Addr, r: Addr): Unit = {
    ctsetChild(cond, selector, node, isRight, l.id, l.pos, r.id, r.pos)
  }

  // [STAGE: Oblivious Direction Calculus] - Determines traversal direction without branching.
  private def getDirection(node: ORAMNode, k: Int): Int = {
    val isReal = if (!node.isDummy) 1 else 0
    var ret = EnigMap.B_LEFT
    val isMatch = if (isReal == 1 && k == node.key) 1 else 0
    val isRight = if (isReal == 1 && k > node.key) 1 else 0
    
    ret = EnigMap.cMove(isMatch, ret, EnigMap.B_BALANCED)
    ret = EnigMap.cMove(isRight, ret, EnigMap.B_RIGHT)
    ret
  }

  val NO_REBALANCE = 0
  val DIRECT_REBALANCE = 1
  val ROT2 = 2
  val ROT3 = 3

  def insert(k: Int, v: Int): Unit = {
    // [STAGE: PASS 1 - Find & Register] - First pass of the oblivious insertion. 
    // Obliviously traverses the tree to find the insertion point, modifies the value if it exists, and computes rotation metadata.
    val numLeaves = 1 << oram.L
    var currP = Addr(-1, -1)
    var curr = Addr(rootId, rootPos)
    var nCurr = Addr(-1, -1)
    
    var newPos, newPos0, newPos1 = 0
    var newBlock = Addr(-1, -1)

    var dir = EnigMap.B_BALANCED
    var pDir1 = EnigMap.B_BALANCED
    var pDir2 = EnigMap.B_BALANCED

    var A = Addr(-1, fakePos); var B = Addr(-1, fakePos); var C = Addr(-1, fakePos); var D = Addr(-1, fakePos)
    var E = Addr(-1, fakePos); var F = Addr(-1, fakePos); var G = Addr(-1, fakePos); var X = Addr(-1, fakePos)
    
    var vB, vF, vD = 0
    var kB, kF, kD = 0

    var matchFound = false
    var rotType = NO_REBALANCE
    var unState = 10
    var dirArg1 = EnigMap.B_BALANCED
    var dirArg2 = EnigMap.B_BALANCED
    var other = Addr(-1, fakePos)

    var contained = false
    var inserted = false
    var right = false

    def goNextCond(cond: Boolean, node: ORAMNode, np: Int): Unit = {
      val c = if(cond) 1 else 0
      dir = EnigMap.cMove(c, dir, getDirection(node, k))
      right = EnigMap.cMoveBool(c, right, dir == EnigMap.B_RIGHT)
      matchFound = EnigMap.cMoveBool(c, matchFound, dir == EnigMap.B_BALANCED)

      ctsetAddr(cond, right, curr, node.leftId, node.leftPos, node.rightId, node.rightPos)
      ctsetAddr(cond, !right, other, node.leftId, node.leftPos, node.rightId, node.rightPos)

      val cNotRight = if(cond && !right) 1 else 0
      val cRight = if(cond && right) 1 else 0
      node.leftPos = EnigMap.cMove(cNotRight, node.leftPos, np)
      node.rightPos = EnigMap.cMove(cRight, node.rightPos, np)

      ctsetAddr(cond, right, nCurr, node.leftId, node.leftPos, node.rightId, node.rightPos)
    }

    newBlock.pos = EnigMap.randomInt(numLeaves)
    val allocatedNode = oram.allocNode(newBlock.pos)
    newBlock.id = allocatedNode.id
    
    allocatedNode.balance = EnigMap.B_BALANCED
    allocatedNode.key = k; allocatedNode.value = v
    allocatedNode.leftId = -1; allocatedNode.leftPos = fakePos
    allocatedNode.rightId = -1; allocatedNode.rightPos = fakePos
    
    // [STAGE: Safe Allocation] - Safely allocates the new node into the ORAM stash.
    // Crucial fix: We only push to the stash. Forcing an eviction here would fatally overwrite unread valid paths.
    oram.insertNewNode(allocatedNode)

    newPos = EnigMap.randomInt(numLeaves)
    newPos0 = newPos
    newPos1 = EnigMap.randomInt(numLeaves)

    for (i <- 0 until MAX_SEARCH_STEPS) {
      val oldCurrPos = if (curr.id == -1) fakePos else curr.pos
      val currBlock = oram.readAndRemap(curr.id, oldCurrPos, newPos)
      
      fakePos = EnigMap.cMove(if(curr.id == -1) 1 else 0, fakePos, newPos) 
      curr.pos = EnigMap.cMove(if(curr.id == -1) 1 else 0, curr.pos, newPos)

      dir = getDirection(currBlock, k)
      pDir2 = pDir1
      pDir1 = dir
      currP.id = curr.id; currP.pos = curr.pos
      currP.pos = newPos
      newPos = EnigMap.randomInt(numLeaves)
      
      goNextCond(true, currBlock, newPos) 

      if (i > 0) {
        // [STAGE: State Machine & Rotation Identification] - Obliviously tracks the tree balance states to determine if ROT2, ROT3, or direct rebalancing is needed.
        val case0 = (currBlock.balance != EnigMap.B_BALANCED) && (currP.id != -1)
        val case0_0 = case0 && (currBlock.balance != pDir1)
        
        val case1 = !case0 && (unState == 1) 
        val case1_1 = case1 && (pDir1 == pDir2)
        val case1_1_1 = case1_1 && (nCurr.id == -1)
        
        val case2 = !case0 && !case1 && (unState == 2)
        val case2_1 = case2 && (D.id != -1)
        val case2_1_1 = case2_1 && (nCurr.id == -1)
        val case2_1_2 = case2_1 && (dir != dirArg1)
        val case2_2 = case2 && !case2_1

        unState = EnigMap.cMove(if(case0) 1 else 0, unState, 0)
        cmovAddr(case0, B, currP)
        cmovAddr(case0, A, other)
        cmovAddr(case0, F, nCurr)
        vB = EnigMap.cMove(if(case0) 1 else 0, vB, currBlock.value)
        kB = EnigMap.cMove(if(case0) 1 else 0, kB, currBlock.key)
        rotType = EnigMap.cMove(if(case0_0) 1 else 0, rotType, DIRECT_REBALANCE)
        unState = EnigMap.cMove(if(case0_0) 1 else 0, unState, 3)

        cmovAddr(case1, G, other)
        cmovAddr(case1, D, nCurr)
        vF = EnigMap.cMove(if(case1) 1 else 0, vF, currBlock.value)
        kF = EnigMap.cMove(if(case1) 1 else 0, kF, currBlock.key)
        dirArg1 = EnigMap.cMove(if(case1) 1 else 0, dirArg1, pDir2)
        rotType = EnigMap.cMove(if(case1_1) 1 else 0, rotType, ROT2)
        unState = EnigMap.cMove(if(case1_1) 1 else 0, unState, 3)
        cmovAddr(case1_1_1, D, newBlock)

        cmovAddr(case2_1, C, other)
        cmovAddr(case2_1, E, nCurr)
        cmovAddr(case2_1_1, E, newBlock)
        cxchgAddr(case2_1_2, C, E)
        vD = EnigMap.cMove(if(case2_1) 1 else 0, vD, currBlock.value)
        kD = EnigMap.cMove(if(case2_1) 1 else 0, kD, currBlock.key)
        rotType = EnigMap.cMove(if(case2_1) 1 else 0, rotType, ROT3)
        dirArg2 = EnigMap.cMove(if(case2_1) 1 else 0, dirArg2, dir)

        cmovAddrVal(case2_2, E, -1, fakePos)
        cmovAddrVal(case2_2, C, -1, fakePos)
        cmovAddr(case2_2, D, newBlock)
        vD = EnigMap.cMove(if(case2_2) 1 else 0, vD, v)
        kD = EnigMap.cMove(if(case2_2) 1 else 0, kD, k)
        rotType = EnigMap.cMove(if(case2_2) 1 else 0, rotType, ROT3)
        dirArg2 = EnigMap.cMove(if(case2_2) 1 else 0, dirArg2, EnigMap.B_BALANCED)

        unState += 1
      }

      contained = EnigMap.cMoveBool(if(matchFound) 1 else 0, contained, true)
      currBlock.value = EnigMap.cMove(if(matchFound) 1 else 0, currBlock.value, v)

      val cond0 = !contained && !inserted && (curr.id == -1)
      val cond0_notRight = cond0 && !right
      val cond0_right = cond0 && right
      currBlock.leftId = EnigMap.cMove(if(cond0_notRight) 1 else 0, currBlock.leftId, newBlock.id)
      currBlock.leftPos = EnigMap.cMove(if(cond0_notRight) 1 else 0, currBlock.leftPos, newBlock.pos)
      currBlock.rightId = EnigMap.cMove(if(cond0_right) 1 else 0, currBlock.rightId, newBlock.id)
      currBlock.rightPos = EnigMap.cMove(if(cond0_right) 1 else 0, currBlock.rightPos, newBlock.pos)
      
      cmovAddrVal(cond0, curr, -1, fakePos)
      inserted = EnigMap.cMoveBool(if(cond0) 1 else 0, inserted, true)

      oram.writeAndEvict(oldCurrPos, currBlock)
      curr.pos = EnigMap.cMove(if(curr.id == -1) 1 else 0, curr.pos, fakePos)
    }
    rootPos = newPos0

    // [STAGE: PASS 2 - Execution of Rotations] - Second pass of the insertion. 
    // Obliviously applies the calculated rotations (ROT2/ROT3) and fixes AVL balance factors without leaking structure.
    newPos = EnigMap.randomInt(numLeaves)
    var rebalancing = false
    
    cmovAddrVal(inserted, curr, rootId, rootPos)
    rootPos = EnigMap.cMove(if(inserted) 1 else 0, rootPos, newPos)
    
    cmovAddrVal(!inserted, curr, -1, fakePos)

    for (i <- 0 until MAX_SEARCH_STEPS) {
      val oldCurrPos = if (curr.id == -1) fakePos else curr.pos
      val currBlock = oram.readAndRemap(curr.id, oldCurrPos, newPos)
      
      fakePos = EnigMap.cMove(if(curr.id == -1) 1 else 0, fakePos, newPos)
      curr.pos = EnigMap.cMove(if(curr.id == -1) 1 else 0, curr.pos, newPos)
      
      val isRealPass2 = if (!currBlock.isDummy) 1 else 0
      val isMatchPass2 = if (isRealPass2 == 1 && currBlock.key == k) 1 else 0
      rebalancing = EnigMap.cMoveBool(isMatchPass2, rebalancing, false)

      val cond_dr = (rotType == DIRECT_REBALANCE) && (curr.id == B.id) && (curr.id != -1)
      val cond_r2_1 = !cond_dr && (rotType == ROT2) && (curr.id == B.id) && (curr.id != -1)
      val cond_r2_2 = !cond_dr && !cond_r2_1 && (rotType == ROT2) && (curr.id == F.id) && (curr.id != -1)
      val cond_r3_1 = !cond_dr && !cond_r2_1 && !cond_r2_2 && (rotType == ROT3) && (curr.id == B.id) && (curr.id != -1)
      val cond_r3_2 = !cond_dr && !cond_r2_1 && !cond_r2_2 && !cond_r3_1 && (rotType == ROT3) && (curr.id == F.id) && (curr.id != -1)
      val cond_r3_2_1 = cond_r3_2 && (dirArg2 != EnigMap.B_BALANCED)
      val cond_r3_2_1_1 = cond_r3_2_1 && (dirArg1 == dirArg2)
      val cond_r3_2_1_2 = cond_r3_2_1 && !cond_r3_2_1_1
      val cond_r3_2_2 = cond_r3_2 && !cond_r3_2_1
      val cond_r3_3 = !cond_dr && !cond_r2_1 && !cond_r2_2 && !cond_r3_1 && !cond_r3_2 && (rotType == ROT3) && (curr.id == D.id) && (curr.id != -1)
      val cond_r3_3_1 = cond_r3_3 && (dirArg2 != dirArg1) && (dirArg2 != EnigMap.B_BALANCED)
      val cond_r3_3_2 = cond_r3_3 && !cond_r3_3_1
      val cond_upd = !cond_dr && !cond_r2_1 && !cond_r2_2 && !cond_r3_1 && !cond_r3_2 && !cond_r3_3
      val cond_upd_1 = cond_upd && rebalancing
      val cond_upd_2 = cond_upd && !cond_upd_1 && (i == 0) && (rotType == NO_REBALANCE)

      currBlock.balance = EnigMap.cMove(if(cond_dr) 1 else 0, currBlock.balance, EnigMap.B_BALANCED)
      rebalancing = EnigMap.cMoveBool(if(cond_dr) 1 else 0, rebalancing, true)
      newPos = EnigMap.cMove(if(cond_dr) 1 else 0, newPos, EnigMap.randomInt(numLeaves))
      goNextCond(cond_dr, currBlock, newPos)

      currBlock.value = EnigMap.cMove(if(cond_r2_1) 1 else 0, currBlock.value, vF)
      currBlock.key = EnigMap.cMove(if(cond_r2_1) 1 else 0, currBlock.key, kF)
      currBlock.balance = EnigMap.cMove(if(cond_r2_1) 1 else 0, currBlock.balance, EnigMap.B_BALANCED)
      cmovAddr(cond_r2_1, curr, F)
      newPos = EnigMap.cMove(if(cond_r2_1) 1 else 0, newPos, EnigMap.randomInt(numLeaves))
      F.pos = EnigMap.cMove(if(cond_r2_1) 1 else 0, F.pos, newPos)
      newPos0 = EnigMap.cMove(if(cond_r2_1) 1 else 0, newPos0, EnigMap.randomInt(numLeaves))
      newPos1 = EnigMap.cMove(if(cond_r2_1) 1 else 0, newPos1, D.pos)
      D.pos = EnigMap.cMove(if(cond_r2_1) 1 else 0, D.pos, newPos0)
      
      ctsetChild(cond_r2_1, dirArg1 == EnigMap.B_LEFT, currBlock, isRight=false, F, D)
      ctsetChild(cond_r2_1, dirArg1 == EnigMap.B_RIGHT, currBlock, isRight=true, F, D)

      currBlock.value = EnigMap.cMove(if(cond_r2_2) 1 else 0, currBlock.value, vB)
      currBlock.key = EnigMap.cMove(if(cond_r2_2) 1 else 0, currBlock.key, kB)
      currBlock.balance = EnigMap.cMove(if(cond_r2_2) 1 else 0, currBlock.balance, EnigMap.B_BALANCED)
      cmovAddr(cond_r2_2, curr, D)
      curr.pos = EnigMap.cMove(if(cond_r2_2) 1 else 0, curr.pos, newPos1)
      newPos = EnigMap.cMove(if(cond_r2_2) 1 else 0, newPos, newPos0)
      
      ctsetChild(cond_r2_2, dirArg1 == EnigMap.B_LEFT, currBlock, isRight=false, A, G)
      ctsetChild(cond_r2_2, dirArg1 == EnigMap.B_RIGHT, currBlock, isRight=true, A, G)
      rebalancing = EnigMap.cMoveBool(if(cond_r2_2) 1 else 0, rebalancing, true)

      currBlock.value = EnigMap.cMove(if(cond_r3_1) 1 else 0, currBlock.value, vD)
      currBlock.key = EnigMap.cMove(if(cond_r3_1) 1 else 0, currBlock.key, kD)
      currBlock.balance = EnigMap.cMove(if(cond_r3_1) 1 else 0, currBlock.balance, EnigMap.B_BALANCED)
      cmovAddr(cond_r3_1, curr, F)
      newPos = EnigMap.cMove(if(cond_r3_1) 1 else 0, newPos, EnigMap.randomInt(numLeaves))
      F.pos = EnigMap.cMove(if(cond_r3_1) 1 else 0, F.pos, newPos)
      newPos0 = EnigMap.cMove(if(cond_r3_1) 1 else 0, newPos0, D.pos)
      D.pos = EnigMap.cMove(if(cond_r3_1) 1 else 0, D.pos, EnigMap.randomInt(numLeaves))
      
      ctsetChild(cond_r3_1, dirArg1 == EnigMap.B_RIGHT, currBlock, isRight=false, D, F)
      ctsetChild(cond_r3_1, dirArg1 == EnigMap.B_LEFT, currBlock, isRight=true, D, F)

      currBlock.value = EnigMap.cMove(if(cond_r3_2) 1 else 0, currBlock.value, vB)
      currBlock.key = EnigMap.cMove(if(cond_r3_2) 1 else 0, currBlock.key, kB)
      currBlock.balance = EnigMap.cMove(if(cond_r3_2_1_1) 1 else 0, currBlock.balance, 1 - dirArg1)
      cmovAddr(cond_r3_2_1_1, X, E)
      newPos1 = EnigMap.cMove(if(cond_r3_2_1_1) 1 else 0, newPos1, EnigMap.randomInt(numLeaves))
      E.pos = EnigMap.cMove(if(cond_r3_2_1_1) 1 else 0, E.pos, newPos1)
      currBlock.balance = EnigMap.cMove(if(cond_r3_2_1_2) 1 else 0, currBlock.balance, EnigMap.B_BALANCED)
      cmovAddr(cond_r3_2_1_2, X, C)
      newPos1 = EnigMap.cMove(if(cond_r3_2_1_2) 1 else 0, newPos1, EnigMap.randomInt(numLeaves))
      C.pos = EnigMap.cMove(if(cond_r3_2_1_2) 1 else 0, C.pos, newPos1)
      currBlock.balance = EnigMap.cMove(if(cond_r3_2_2) 1 else 0, currBlock.balance, EnigMap.B_BALANCED)
      
      cmovAddrVal(cond_r3_2_2, X, -1, fakePos)
      
      newPos = EnigMap.cMove(if(cond_r3_2) 1 else 0, newPos, D.pos)
      cmovAddr(cond_r3_2, curr, D)
      curr.pos = EnigMap.cMove(if(cond_r3_2) 1 else 0, curr.pos, newPos0)
      
      ctsetChild(cond_r3_2, dirArg1 == EnigMap.B_LEFT, currBlock, isRight=false, A, C)
      ctsetChild(cond_r3_2, dirArg1 == EnigMap.B_RIGHT, currBlock, isRight=true, A, C)

      currBlock.value = EnigMap.cMove(if(cond_r3_3) 1 else 0, currBlock.value, vF)
      currBlock.key = EnigMap.cMove(if(cond_r3_3) 1 else 0, currBlock.key, kF)
      currBlock.balance = EnigMap.cMove(if(cond_r3_3_1) 1 else 0, currBlock.balance, dirArg1)
      currBlock.balance = EnigMap.cMove(if(cond_r3_3_2) 1 else 0, currBlock.balance, EnigMap.B_BALANCED)
      cmovAddr(cond_r3_3, curr, X)
      newPos = EnigMap.cMove(if(cond_r3_3) 1 else 0, newPos, newPos1)
      
      ctsetChild(cond_r3_3, dirArg1 == EnigMap.B_LEFT, currBlock, isRight=false, E, G)
      ctsetChild(cond_r3_3, dirArg1 == EnigMap.B_RIGHT, currBlock, isRight=true, E, G)
      rebalancing = EnigMap.cMoveBool(if(cond_r3_3) 1 else 0, rebalancing, true)

      newPos = EnigMap.cMove(if(cond_upd) 1 else 0, newPos, EnigMap.randomInt(numLeaves))
      goNextCond(cond_upd, currBlock, newPos)
      currBlock.balance = EnigMap.cMove(if(cond_upd_1) 1 else 0, currBlock.balance, dir)
      rebalancing = EnigMap.cMoveBool(if(cond_upd_2) 1 else 0, rebalancing, true)

      oram.writeAndEvict(oldCurrPos, currBlock)
      curr.pos = EnigMap.cMove(if(curr.id == -1) 1 else 0, curr.pos, fakePos)
    }
  }
}
