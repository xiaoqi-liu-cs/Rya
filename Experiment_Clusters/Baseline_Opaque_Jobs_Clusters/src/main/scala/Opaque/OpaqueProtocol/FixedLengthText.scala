package Opaque

// ===============================================================================================
// Fixed-length wire format for the records column sort ships.
//
// Kryo writes an Array[String] field by field and writes a repeated object only once, so a real
// NY Taxi record takes ~109 B while a filler slot (one Array.fill(numFields)("DUMMY") shared by
// every slot of a column) takes 40 B. A block's byte size then depends on how many of its slots
// are real, and the arm gets a serialization discount that Rya - which pads every record to a
// public length (FixedLengthRecord) - does not get.
//
// Every record is therefore carried as ONE ASCII line of a PUBLIC length: the fields joined by ','
// and padded with spaces. Kryo writes it as one bulk string, the same number of bytes for a real
// record and for a filler. The array stays an Array[String], so column sort, the oblivious sorts
// and the reducer jobs are unchanged; decode() restores the fields at the end of column sort.
// ===============================================================================================
object FixedLengthText {

  private final val SEP = ','

  /** Encoded width of a record: the fields joined by ','. Fields never contain ',' (DataLoader splits on it). */
  def width(record: Array[String]): Int = {
    var w = if (record.isEmpty) 0 else record.length - 1
    var i = 0
    while (i < record.length) { w += record(i).length; i += 1 }
    w
  }

  /** The record as a single line of exactly `w` characters. Throws if the record needs more. */
  def encode(record: Array[String], w: Int): Array[String] = {
    val sb = new StringBuilder(w)
    var i = 0
    while (i < record.length) { if (i > 0) sb.append(SEP); sb.append(record(i)); i += 1 }
    require(sb.length <= w, s"record needs ${sb.length} characters, RECORD_WIDTH is $w")
    while (sb.length < w) sb.append(' ')
    Array(sb.toString)
  }

  /** What every padded slot of a column carries, so that a filler costs exactly what a record costs. */
  def filler(numFields: Int, w: Int): Array[String] = encode(Array.fill(numFields)("DUMMY"), w)

  /** Back to the fields. The padding is trailing spaces, and DataLoader trimmed every field. */
  def decode(line: Array[String]): Array[String] = {
    if (line.length != 1) return line   // already decoded, or a record the reducer jobs built themselves
    var end = line(0).length
    while (end > 0 && line(0).charAt(end - 1) == ' ') end -= 1
    line(0).substring(0, end).split(",", -1)
  }
}
