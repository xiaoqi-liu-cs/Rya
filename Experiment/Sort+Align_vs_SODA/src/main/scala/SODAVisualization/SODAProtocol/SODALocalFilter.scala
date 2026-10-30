package SODAVisualization

import SODACommon._

// =================================================================================================
// SODA's oblivious local filter with SODA's output size |R| = cnt, the number of valid records:
//   paper    Alg. 2 (OLocalFilter): line 7 allocates R of size |R| = cnt, chunks of size |R|;
//   released flare enclave/src/obliv_comp/obliv_filter.rs::obliv_local_filter: `len` = number of valid items, chunked branch
//            iff 0 < len <= |data|/2 (chunk size len), sort branch iff len > |data|/2,
//            then `data.truncate(len)`.
//
// Copy of TEST_SODA/SODA_Jobs Soda/LocalFilterStrict.scala, itself a copy of TestSoda.LocalFilter (TEST_SODA, verified). The only changes: the output / chunk size is
// cnt (TestSoda.LocalFilter used the public bound k, TEST_SODA README D3), the released branch tests
// cnt (as the code does), and the packed chunk sort takes the key bound k separately, because keys
// are in [0, k) while positions are in [0, cnt).
// Like SODA, the output size reveals cnt (SODA's security definition allows the output size).
// The last chunk is padded with bottom slots to a full chunk, as the released code resizes `data` to a
// multiple of len (Alg. 2 line 8 writes |D|/cnt chunks). Every sort is SODA's OSort (OSort.scala):
// the chunk sort of line 18 packs (pos, valid, key, count) into one Long when it fits in 63 bits.
// =================================================================================================
object SODALocalFilter {
  private val BOT: Long = java.lang.Long.MAX_VALUE

  // Chunk sort of Alg. 2 line 18 (same packing as TestSoda.LocalFilter.ChunkSorter).
  private final class ChunkSorter(chunk: Int, keyBound: Int, maxCount: Int) {
    private def bits(x: Long): Int = 64 - java.lang.Long.numberOfLeadingZeros(math.max(x, 1L))
    private val keyBits = bits(keyBound.toLong - 1)
    private val cntBits = bits(maxCount.toLong)
    private val posBits = bits(chunk.toLong)        // positions 0..chunk-1 plus the bottom value
    private val packable = posBits + 1 + keyBits + cntBits <= 63
    private val posBot = (1L << posBits) - 1
    private val vShift = keyBits + cntBits
    private val pShift = vShift + 1
    private val keyMask = (1L << keyBits) - 1
    private val cntMask = (1L << cntBits) - 1
    private lazy val buf = new Array[Long](chunk)

    def sort(cm: Array[Long], cp: Array[Long]): Unit = {
      if (!packable) { OSort.sortPair(cm, cp); return }
      var t = 0
      while (t < chunk) {
        val pt = cm(t)
        val d = pt ^ BOT
        val hasPos = (d | -d) >> 63
        val p = (pt & hasPos) | (posBot & ~hasPos)
        val r = cp(t)
        val v = recValid(r)
        buf(t) = (p << pShift) | (v << vShift) |
                 ((recKey(r).toLong & keyMask) << cntBits) | (recCount(r).toLong & cntMask)
        t += 1
      }
      OSort.sort(buf)
      t = 0
      while (t < chunk) {
        val x = buf(t)
        val p = x >>> pShift
        val dp = p ^ posBot
        val hasPos = (dp | -dp) >> 63
        val validMask = -((x >>> vShift) & 1L)
        val key = ((x >>> cntBits) & keyMask).toInt
        val cnt = (x & cntMask).toInt
        val r = (rec(key, cnt, valid = true) & validMask) | (INVALID_BIT & ~validMask)
        cm(t) = (p & hasPos) | (BOT & ~hasPos)
        cp(t) = (r & hasPos) | (EMPTY & ~hasPos)
        t += 1
      }
    }
  }

  // Alg. 2 lines 2-6: number the valid records 0, 1, 2, ... in order; returns (pos, cnt).
  private def annotate(D: Array[Long]): (Array[Long], Int) = {
    val pos = new Array[Long](D.length)
    var cnt = 0L
    var i = 0
    while (i < D.length) {
      val v = recValid(D(i))
      val vMask = -v
      pos(i) = (cnt & vMask) | (BOT & ~vMask)   // cmov(d.valid, d.pos, cnt)
      cnt += v                                  // cmov(d.valid, cnt, cnt + 1)
      i += 1
    }
    Vis.step13Annotate(D, pos, cnt)                                                                 // [VIS]
    (pos, cnt.toInt)
  }

  // Alg. 2 lines 9-17 for one chunk (unchanged from TestSoda.LocalFilter, k renamed to chunk).
  private def loadChunk(D: Array[Long], pos: Array[Long], base: Int, chunk: Int,
                        start: Long, cm: Array[Long], cp: Array[Long]): Long = {
    var t = 0
    while (t < chunk) {
      val idx = base + t
      if (idx < D.length) { cm(t) = pos(idx); cp(t) = D(idx) }   // public index test
      else { cm(t) = BOT; cp(t) = EMPTY }                         // padding to a multiple of the chunk
      t += 1
    }
    Vis.chunkLoaded(base, chunk, start, cm, cp)                                                     // [VIS]
    var cur = 0L
    var last = start - 1
    t = 0
    while (t < chunk) {
      val pt = cm(t)
      val d = pt ^ BOT
      val hasPos = (d | -d) >> 63
      last = (pt & hasPos) | (last & ~hasPos)
      val fill = ((cur - start) >> 63) & ~hasPos
      cm(t) = (cur & fill) | (pt & ~fill)
      cur += fill & 1L
      t += 1
    }
    Vis.chunkFilled(cm, cp, start, last)                                                            // [VIS]
    last + 1
  }

  // -----------------------------------------------------------------------------------------------
  // PAPER, Alg. 2: R of |R| = cnt slots, chunks of |R|, every chunk merged into R.
  // -----------------------------------------------------------------------------------------------
  def chunked(D: Array[Long], keyBound: Int, countBound: Int): Array[Long] = {
    val (pos, cnt) = annotate(D)                     // lines 2-6
    if (cnt == 0) return new Array[Long](0)
    val R = Array.fill[Long](cnt)(EMPTY)             // line 7: |R| = cnt
    var start = 0L
    val numChunks = (D.length + cnt - 1) / cnt
    Vis.step14Start(cnt, D.length, numChunks)                                                       // [VIS]
    val sorter = new ChunkSorter(cnt, keyBound, countBound)
    val cm = new Array[Long](cnt)
    val cp = new Array[Long](cnt)
    var ci = 0
    while (ci < numChunks) {                         // line 8
      start = loadChunk(D, pos, ci * cnt, cnt, start, cm, cp)   // lines 9-17
      sorter.sort(cm, cp)                            // line 18: OSort(chunk, pos)
      Vis.chunkSorted(cm, cp)                                                                       // [VIS]
      var j = 0
      while (j < cnt) {                              // lines 19-21
        val dr = R(j) ^ EMPTY
        val isEmpty = ~((dr | -dr) >> 63)            // R[j] = bottom
        val dc = cm(j) ^ BOT
        val hasPos = (dc | -dc) >> 63                // chunk[j].pos != bottom
        val c = isEmpty & hasPos
        R(j) = (cp(j) & c) | (R(j) & ~c)             // cmov(c, R[j], chunk[j])
        j += 1
      }
      Vis.chunkCopied(R)                                                                            // [VIS]
      ci += 1
    }
    R
  }

  // -----------------------------------------------------------------------------------------------
  // RELEASED, obliv_local_filter: branch on len = cnt; output truncated to len.
  // -----------------------------------------------------------------------------------------------
  def released(D: Array[Long], keyBound: Int, countBound: Int): Array[Long] = {
    val (pos, len) = annotate(D)
    if (len == D.length) {
      java.util.Arrays.copyOf(D, len)                 // public output size; valid-first sort is an identity
    } else if (len > 0 && len <= D.length / 2) {
      // data padded to a multiple of len, chunks of len; chunk 0 is the output region `front`
      val numChunks = (D.length + len - 1) / len
      val sorter = new ChunkSorter(len, keyBound, countBound)
      val cm = new Array[Long](len)
      val cp = new Array[Long](len)
      val front = new Array[Long](len)
      var start = 0L
      var ci = 0
      while (ci < numChunks) {
        start = loadChunk(D, pos, ci * len, len, start, cm, cp)
        sorter.sort(cm, cp)                          // tmp.sort_by(c)
        if (ci == 0) {
          System.arraycopy(cp, 0, front, 0, len)
        } else {
          var j = 0
          while (j < len) {
            // if !is_valid(front[j]) && tmp[j].c != MASK_C { front[j] = tmp[j] }
            val notValid = recValid(front(j)) - 1L
            val dc = cm(j) ^ BOT
            val hasPos = (dc | -dc) >> 63
            val c = notValid & hasPos
            front(j) = (cp(j) & c) | (front(j) & ~c)
            j += 1
          }
        }
        ci += 1
      }
      front                                          // data.truncate(len)
    } else if (len > D.length / 2) {
      // data.sort_by(valid first), stable: sorting by pos keeps the valid records in order.
      OSort.sortPair(pos, D)
      java.util.Arrays.copyOf(D, len)                // data.truncate(len)
    } else new Array[Long](0)                        // len == 0
  }
}
