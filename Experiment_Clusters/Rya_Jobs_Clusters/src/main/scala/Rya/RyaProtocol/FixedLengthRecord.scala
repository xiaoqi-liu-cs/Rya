package Rya

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8

// ===============================================================================================
// Fixed-length wire format of the weaver -> reducer shuffle.
//
// Kryo writes an Array[String] field by field and writes a repeated object only once, so a real
// NY Taxi record takes ~109 B while OALLOC's dummy (one "DUMMY" object referenced numFields times)
// takes 40 B, and the byte size of a shuffle block reveals how many dummies it holds. Every pair is
// therefore shipped as ONE byte array of a PUBLIC length, which Kryo writes as length + bytes, the
// same for reals and dummies. Records are encoded once, in the mapper (RyaProtocol, Step 1), and stay
// these bytes through the weaver (OHIST, OALLOC) and the reducer for as long as they can (see JobsFunctions): an Array[String] costs ~48 B of JVM objects per field, a NY Taxi record 949 B, the
// same record as this array 148 B.
//
// Layout: [key: 4 B][numFields: varint]([field length: varint][UTF-8 bytes])*[zero padding]
// ===============================================================================================
object FixedLengthRecord {

  /** Encoded size of a record, before padding. */
  def size(record: Array[String]): Int = {
    var s = 4 + varIntSize(record.length)
    for (f <- record) { val n = f.getBytes(UTF_8).length; s += varIntSize(n) + n }
    s
  }

  /** (key, record) as exactly `length` bytes. Throws BufferOverflowException if it needs more. */
  def encode(key: Int, record: Array[String], length: Int): Array[Byte] = {
    val buf = ByteBuffer.allocate(length)   // zero-filled, so the tail is the padding
    buf.putInt(key)
    putVarInt(buf, record.length)
    for (f <- record) { val b = f.getBytes(UTF_8); putVarInt(buf, b.length); buf.put(b) }
    buf.array()
  }

  /** The key, from its fixed offset. */
  def key(bytes: Array[Byte]): Int =
    ((bytes(0) & 0xFF) << 24) | ((bytes(1) & 0xFF) << 16) | ((bytes(2) & 0xFF) << 8) | (bytes(3) & 0xFF)

  /** Field `i` alone, without building the other fields: a reducer job that needs one column never
   *  materialises the whole record. Reads exactly i + 1 field-length varints, a public count, and
   *  "" when the record has fewer fields. */
  def field(bytes: Array[Byte], i: Int): String = {
    val buf = ByteBuffer.wrap(bytes)
    buf.position(4)
    val numFields = getVarInt(buf)
    if (i >= numFields) return ""
    var f = 0
    while (f < i) { val n = getVarInt(buf); buf.position(buf.position() + n); f += 1 }
    val n = getVarInt(buf)
    new String(bytes, buf.position(), n, UTF_8)
  }

  /** Only the record, for results that are already keyed. */
  def record(bytes: Array[Byte]): Array[String] = decode(bytes)._2

  def decode(bytes: Array[Byte]): (Int, Array[String]) = {
    val buf = ByteBuffer.wrap(bytes)
    val key = buf.getInt()
    val record = Array.fill(getVarInt(buf)) {
      val n = getVarInt(buf)
      val f = new String(bytes, buf.position(), n, UTF_8)
      buf.position(buf.position() + n)
      f
    }
    (key, record)
  }

  private def varIntSize(v: Int): Int =
    if (v < (1 << 7)) 1 else if (v < (1 << 14)) 2 else if (v < (1 << 21)) 3 else if (v < (1 << 28)) 4 else 5

  private def putVarInt(buf: ByteBuffer, v: Int): Unit = {
    var x = v
    while ((x & ~0x7F) != 0) { buf.put(((x & 0x7F) | 0x80).toByte); x >>>= 7 }
    buf.put(x.toByte)
  }

  private def getVarInt(buf: ByteBuffer): Int = {
    var x = 0; var shift = 0; var b = 0
    do { b = buf.get(); x |= (b & 0x7F) << shift; shift += 7 } while ((b & 0x80) != 0)
    x
  }
}
