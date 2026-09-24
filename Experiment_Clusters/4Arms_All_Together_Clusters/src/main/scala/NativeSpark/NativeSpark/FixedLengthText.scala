package NativeSpark

import java.nio.charset.StandardCharsets.UTF_8


// ===============================================================================================
// Fixed-length byte format for every original record ColumnSort ships.
//
// A Scala Array[String] is a graph of per-field String objects.  Keeping that graph through the
// five ColumnSort shuffle/build rounds dominates enclave memory, even when its serialized form is
// padded.  We instead encode the fields once, before OpaqueProtocol, into one UTF-8 byte array of a
// public width.  ColumnSort and INTRASORT then move only byte-array references; field strings are
// materialised only at the result boundary or for a reducer operation that actually needs a field.
// ===============================================================================================
object FixedLengthText {

  private final val SEP: Byte = ','.toByte
  private final val PAD: Byte = ' '.toByte

  /** Encoded UTF-8 width of a record: its fields joined by ',' bytes. */
  def width(record: Array[String]): Int = {
    var w = if (record.isEmpty) 0 else record.length - 1
    var i = 0
    while (i < record.length) { w += record(i).getBytes(UTF_8).length; i += 1 }
    w
  }

  /** Encodes one record as exactly `w` bytes, padded with spaces at the public tail. */
  def encode(record: Array[String], w: Int): Array[Byte] = {
    val out = new Array[Byte](w)
    var p = 0
    var i = 0
    while (i < record.length) {
      if (i > 0) { require(p < w, s"record needs more than RECORD_WIDTH=$w bytes"); out(p) = SEP; p += 1 }
      val field = record(i).getBytes(UTF_8)
      require(p + field.length <= w, s"record needs ${p + field.length} bytes, RECORD_WIDTH is $w")
      System.arraycopy(field, 0, out, p, field.length)
      p += field.length
      i += 1
    }
    java.util.Arrays.fill(out, p, w, PAD)
    out
  }

  /** What every padded slot carries, so filler and real slots have the same public byte width. */
  def filler(numFields: Int, w: Int): Array[Byte] = encode(Array.fill(numFields)("DUMMY"), w)

  /** Reads exactly one field without materialising the other fields. */
  def field(bytes: Array[Byte], fieldIndex: Int): String = {
    if (fieldIndex < 0) return ""
    val end = contentEnd(bytes)
    var start = 0
    var current = 0
    var p = 0
    while (p < end && current < fieldIndex) {
      if (bytes(p) == SEP) { current += 1; start = p + 1 }
      p += 1
    }
    if (current != fieldIndex) return ""
    var fieldEnd = start
    while (fieldEnd < end && bytes(fieldEnd) != SEP) fieldEnd += 1
    new String(bytes, start, fieldEnd - start, UTF_8)
  }

  /** Back to fields at the user-facing result boundary. */
  def decode(bytes: Array[Byte]): Array[String] = {
    val end = contentEnd(bytes)
    new String(bytes, 0, end, UTF_8).split(",", -1)
  }

  /** Rebuilds a fixed-width row after a reducer changes one field. */
  def replaceField(bytes: Array[Byte], fieldIndex: Int, value: String): Array[Byte] = {
    val fields = decode(bytes)
    if (fieldIndex < 0 || fieldIndex >= fields.length) bytes
    else { fields(fieldIndex) = value; encode(fields, bytes.length) }
  }

  private def contentEnd(bytes: Array[Byte]): Int = {
    var end = bytes.length
    while (end > 0 && bytes(end - 1) == PAD) end -= 1
    end
  }
}
