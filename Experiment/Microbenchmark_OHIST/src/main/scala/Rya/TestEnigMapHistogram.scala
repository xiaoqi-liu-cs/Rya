package Rya

object TestEnigMapHistogram {
  def main(args: Array[String]): Unit = {
    require(args.length >= 1, "usage: TestEnigMapHistogram <csv-file> [prefix-sizes] [key-column]")
    val fileName = args(0)
    val prefixSizes = if (args.length >= 2) args(1).split(",").map(_.trim.toInt) else Array(1, 64, 512, 2048)
    val keyColumn = if (args.length >= 3) args(2) else "column0"

    val (allInputKeys, keyUniverse, _) = DataLoader.loadCsvData(fileName, keyColumn)
    require(allInputKeys.nonEmpty, s"no input records found in $fileName")

    prefixSizes.foreach { requestedSize =>
      require(requestedSize > 0, s"prefix size must be positive: $requestedSize")
      val sample = allInputKeys.take(math.min(requestedSize, allInputKeys.length))
      val counts = scala.collection.mutable.HashMap.empty[Int, Int]
      sample.foreach(key => counts.update(key, counts.getOrElse(key, 0) + 1))
      val expected = keyUniverse.map(key => (key, counts.getOrElse(key, 0)))
      val actual = EnigMapHistogram.run(sample, keyUniverse)
      require(expected.sameElements(actual), s"histogram mismatch for prefix size ${sample.length}")
      println(s"[PASS] EnigMap histogram matches plaintext counts for ${sample.length} records and ${keyUniverse.length} keys")
    }
  }
}
