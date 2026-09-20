package Rya

// ===============================================================================================
// Bitonic Sort for a packed Long meta PLUS a text value that breaks meta ties, with the record
// bytes permuted alongside. Used by the Median job when the value column does not fit the 31-bit
// ord() field of meta, i.e. when -DVALUE_STRING=true.
//
// Why a third array instead of packing the value into meta, as the numeric path does:
//   meta is [key:32][isDummy:1][ord(value):31]. A string column has no order-preserving encoding
//   into 31 bits: 31 bits hold under 4 bytes of prefix, and on the Enron Message-ID column 4 bytes
//   separate only 8052 of the 60459 distinct values. The value is therefore carried beside the
//   record and compared in full.
//
// Why not String.compareTo:
//   compareTo returns at the FIRST differing character, so the number of characters it reads - and
//   the cache lines it touches - depends on the two values. Inside the sort that leaks, for every
//   compare-exchange, the position at which two values first differ. The comparison below always
//   reads all WORDS words of both values and has no early exit, so the address sequence depends
//   only on the public width. It returns the same sign as compareTo would.
//
// One exactly typed copy, not a generic T: a generic payload erases to Object[] and the array-store
// type check on every swap made the Record sort 2.5x slower inside SGX.
//
// Precondition, established by the caller (JobsFunctions.runMedian): `vals` holds paddedN * words
// words and every value is blank-padded to the same public width. Space (0x20) orders below every
// character the value column can contain, so padding does not change the lexicographic order - the
// same convention FixedLengthText already uses for the record tail.
// ===============================================================================================
object BitonicSort_String {

  /** Bytes per packed word. Seven, not eight, so a word is always < 2^56 and (y - x) cannot
   *  overflow; that is what lets the comparison be a single arithmetic shift with no branch. */
  final val BYTES_PER_WORD = 7

  /** A word of pure padding: seven space bytes, the same filler padTo used to append. */
  private final val PAD_WORD = 0x0020202020202020L

  /** How many words one value of `width` bytes occupies. PUBLIC: it depends only on the width. */
  def wordsFor(width: Int): Int = (width + BYTES_PER_WORD - 1) / BYTES_PER_WORD

  /**
   * Packs the first `width` bytes of `s`, space-padded, into `words` big-endian words starting at
   * out(base). Called once per record in the ingest loop, never inside the sort.
   *
   * The low 8 bits of each char are taken, which is the UTF-8 byte for the ASCII value columns
   * these experiments read; JobsCheckCorrectness cross-checks the resulting order against
   * String.compareTo on the raw values, so a column that broke that assumption would fail the check
   * rather than silently reorder.
   */
  def pack(s: String, width: Int, out: Array[Long], base: Int, words: Int): Unit = {
    val len = s.length
    var t = 0
    var p = 0
    while (t < words) {
      var acc = 0L
      var b = 0
      while (b < BYTES_PER_WORD) {
        // beyond the value, and beyond the public width, everything is the pad byte
        val c = if (p < len && p < width) (s.charAt(p) & 0xFF) else 0x20
        acc = (acc << 8) | c.toLong
        p += 1
        b += 1
      }
      out(base + t) = acc
      t += 1
    }
  }

  /**
   * The same packing, straight out of the record's own bytes, without building the field's String
   * first. The ingest loop runs once per record, so at 2^23 slots per reducer the String it used to
   * allocate was 8.4 million objects and 8.4 million * width char reads; this reads each byte once
   * and allocates nothing.
   *
   * The field is located exactly as FixedLengthText.field locates it - trailing pad stripped, then
   * `fieldIndex` separators counted - and that is the ONLY place this file duplicates the record
   * format. JobsCheckCorrectness compares the resulting order against String.compareTo on the field
   * as FixedLengthText.field returns it, so the two drifting apart fails the correctness check
   * rather than silently reordering.
   */
  def packField(rec: Array[Byte], fieldIndex: Int, width: Int,
                out: Array[Long], base: Int, words: Int): Unit = {
    val SEP = ','.toByte
    val PAD = ' '.toByte
    var end = rec.length
    while (end > 0 && rec(end - 1) == PAD) end -= 1
    var start = 0
    var current = 0
    var p = 0
    while (p < end && current < fieldIndex) {
      if (rec(p) == SEP) { current += 1; start = p + 1 }
      p += 1
    }
    var from = start
    var until = start
    if (current == fieldIndex) {
      while (until < end && rec(until) != SEP) until += 1
    } else {
      from = 0; until = 0                        // no such field: an empty value, as field() returns ""
    }
    val len = until - from
    var t = 0
    var q = 0
    while (t < words) {
      var acc = 0L
      var b = 0
      while (b < BYTES_PER_WORD) {
        val c = if (q < len && q < width) (rec(from + q) & 0xFF) else 0x20
        acc = (acc << 8) | c.toLong
        q += 1
        b += 1
      }
      out(base + t) = acc
      t += 1
    }
  }

  /** Fills out(base) .. out(base + words - 1) with pure padding. */
  def packFiller(out: Array[Long], base: Int, words: Int): Unit = {
    var t = 0
    while (t < words) { out(base + t) = PAD_WORD; t += 1 }
  }

  // Cache-blocking budget for ONE block, in KB (-DBITONIC_BLOCK_KB, 0 disables). Same rule as
  // BitonicSort_Record, but an element here is 8 B of meta + 8*words of value + 4 B of record
  // reference, so the stride has to be derived from `words` at call time instead of being a val.
  private def blockStride(words: Int): Int = {
    val kb =
      try sys.props.getOrElse("BITONIC_BLOCK_KB", "64").toInt
      catch { case _: NumberFormatException => 64 }
    val budget = kb.toLong * 1024L
    val bytesPerElement = 8L + 8L * words + 4L
    if (budget < 2L * bytesPerElement) 0
    else {
      val MAX_STRIDE = 1 << 26
      var s = 1
      while (s < MAX_STRIDE && 4L * s * bytesPerElement <= budget) s = s * 2
      s
    }
  }

  def sort(meta: Array[Long], vals: Array[Long], records: Array[Array[Byte]], words: Int): Unit = {
    val n = meta.length
    if (n <= 1) return

    // Bitonic Sort requires N to be a power of 2
    var paddedN = 1
    while (paddedN < n) paddedN *= 2

    var paddedMeta = if (n == paddedN) meta else new Array[Long](paddedN)
    var paddedVals = if (n == paddedN) vals else new Array[Long](paddedN * words)
    var paddedRecords = if (n == paddedN) records else new Array[Array[Byte]](paddedN)

    if (n != paddedN) {
      System.arraycopy(meta, 0, paddedMeta, 0, n)
      System.arraycopy(vals, 0, paddedVals, 0, n * words)
      System.arraycopy(records, 0, paddedRecords, 0, n)

      // Long.MaxValue sinks the power-of-two padding to the end. Its value words are never compared
      // for order against a real one (meta already separates them) but they must still be defined,
      // because the comparison reads all of them unconditionally.
      val MAX_META = Long.MaxValue
      val sharedDummyRecord = Array.emptyByteArray

      var i = n
      while (i < paddedN) {
        paddedMeta(i) = MAX_META
        packFiller(paddedVals, i * words, words)
        paddedRecords(i) = sharedDummyRecord
        i += 1
      }
    }

    val BLOCK_STRIDE = blockStride(words)

    // Bitonic Sort Core Logic (Iterative). Identical schedule to BitonicSort_Record: the address
    // sequence depends only on paddedN, words and BLOCK_STRIDE, all public.
    var k = 2
    while (k <= paddedN) {
      var j = k / 2

      // --- Phase 1: strides too large for a block to stay resident ---
      while (j > BLOCK_STRIDE) {
        sweep(paddedMeta, paddedVals, paddedRecords, 0, paddedN, j, k, words)
        j /= 2
      }

      // --- Phase 2: every remaining stride fits inside an aligned block ---
      if (j > 0) {
        val blockSize = if (paddedN < 2 * BLOCK_STRIDE) paddedN else 2 * BLOCK_STRIDE
        var blockStart = 0
        while (blockStart < paddedN) {
          val blockEnd = blockStart + blockSize
          var jj = j
          while (jj > 0) {
            sweep(paddedMeta, paddedVals, paddedRecords, blockStart, blockEnd, jj, k, words)
            jj /= 2
          }
          blockStart += blockSize
        }
      }

      k *= 2
    }

    if (n != paddedN) {
      System.arraycopy(paddedMeta, 0, meta, 0, n)
      System.arraycopy(paddedVals, 0, vals, 0, n * words)
      System.arraycopy(paddedRecords, 0, records, 0, n)

      paddedMeta = null
      paddedVals = null
      paddedRecords = null
    }
  }

  // One compare-exchange sweep at stride j over [from, until).
  private def sweep(pMeta: Array[Long], pVals: Array[Long], pRecords: Array[Array[Byte]],
                    from: Int, until: Int, j: Int, k: Int, words: Int): Unit = {
    var i = from
    while (i < until) {
      // The sort direction is derived from the loop indices i and k ONLY, both public.
      val ascMask = if ((i & k) == 0) -1L else 0L

      var offset = 0
      while (offset < j) {
        val idx1 = i + offset
        val idx2 = idx1 + j

        val metaI = pMeta(idx1)
        val metaL = pMeta(idx2)

        // --- primary: the packed word (key, isDummy); the ord field is 0 on this path -----------
        // metaGt = -1L iff metaI > metaL. Valid because the packing keeps every meta non-negative.
        val metaGt = (metaL - metaI) >> 63
        val mDiff = metaI ^ metaL
        val metaNeq = (mDiff | -mDiff) >> 63        // -1L iff metaI != metaL

        // --- secondary: the value, always evaluated in full --------------------------------------
        // Scanned from the LAST word down to the first, keeping the last non-zero result, which is
        // the comparison at the SMALLEST differing word - exactly what compareTo reports. Every
        // word of both values is read whatever the data is, so the cost of a comparison never
        // reveals where two values first differ, nor whether two slots carry the same key.
        val b1 = idx1 * words
        val b2 = idx2 * words
        var vGt = 0L
        var decided = 0L                            // -1L once a word has settled the comparison
        var t = 0
        while (t < words) {
          val x = pVals(b1 + t)
          val y = pVals(b2 + t)
          val d = x ^ y
          val nz = (d | -d) >> 63                   // -1L iff the words differ
          val g = (y - x) >> 63                     // -1L iff x > y; safe, every word is < 2^56
          // The FIRST differing word decides; later ones are masked out by `decided`. Walking
          // forwards keeps the loop-carried chain to a single OR per iteration (the backwards
          // version carried an AND and an OR), and it reads the two runs in address order.
          vGt |= g & nz & ~decided
          decided |= nz
          t += 1
        }
        val vNeq = decided

        // Lexicographic combine: the meta decides whenever it differs, the value decides otherwise.
        val gtMask = metaGt | (~metaNeq & vGt)
        val neqMask = metaNeq | vNeq

        // swap <=> NOT (ascMask XOR gtMask), EXCEPT on ties. Ties must not swap: the payloads live
        // in other arrays, so swapping two equal elements would still permute their references.
        val swapMask = ~(ascMask ^ gtMask) & neqMask

        // 1. Primitive XOR Swap for the LONG packed MetaData
        val tempM = (metaI ^ metaL) & swapMask
        pMeta(idx1) = metaI ^ tempM
        pMeta(idx2) = metaL ^ tempM

        // 2. The value words, XOR-swapped in place. Both slots are written unconditionally, and the
        // two runs of `words` words are contiguous, so this is two sequential cache-resident
        // streams rather than the pointer chase the Array[String] version paid.
        t = 0
        while (t < words) {
          val x = pVals(b1 + t)
          val y = pVals(b2 + t)
          val tv = (x ^ y) & swapMask
          pVals(b1 + t) = x ^ tv
          pVals(b2 + t) = y ^ tv
          t += 1
        }

        // 3. Record reference swap. Scala/JVM has no CMOV for object references, so this stays a
        // branch; both slots are written either way, so the set of addresses touched does not
        // depend on the data.
        val b = (swapMask & 1L).toInt
        val rI = pRecords(idx1)
        val rL = pRecords(idx2)
        pRecords(idx1) = if (b == 1) rL else rI
        pRecords(idx2) = if (b == 1) rI else rL

        offset += 1
      }
      i += j * 2
    }
  }
}
