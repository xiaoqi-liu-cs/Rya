package Rya

import java.io.File

case class RyaConfig(
    sortAlgo: String,
    ocompactAlgo: String,
    batchSize: Int,
    numBatches: Int,
    keyColumnName: String,
    inputFile: String
)

object RyaConfig {
  // Load all the static arguments from build.sbt
  def load(N: Int, numUniqueKeys: Int): RyaConfig = {
    val sortAlgo = sys.props.getOrElse("OSORT_ALGO", "bitonic").toLowerCase
    val ocompactAlgo = sys.props.getOrElse("OCOMPACT_ALGO", "orcompact").toLowerCase
    
    val keyColumnName = sys.props.getOrElse("KEY_COLUMN_NAME", "coloum0")
    val inputFile = sys.props.getOrElse("INPUT_FILE", "Weaver_0.csv")
    
    val (k, nBatches) = getBatchSizeAndNumBatches(N, numUniqueKeys)
    
    RyaConfig(
      sortAlgo = sortAlgo,
      ocompactAlgo = ocompactAlgo,
      batchSize = k,
      numBatches = nBatches,
      keyColumnName = keyColumnName,
      inputFile = inputFile
    )
  }

  // We need to know numUniqueKeys (by loading file) first in order to calculate batchSize and num of batches.
  // Give some warning regarding BATCH_SIZE from build.sbt
  def getBatchSizeAndNumBatches(N: Int, numUniqueKeys: Int): (Int, Int) = {
    val batchSizeStr = sys.props.getOrElse("BATCH_SIZE", "numUniqueKeys")
    
    val k = if (batchSizeStr == "numUniqueKeys") {
      numUniqueKeys
    } else if (batchSizeStr.startsWith("numUniqueKeys/")) {
      val divisor = batchSizeStr.substring("numUniqueKeys/".length).toInt
      math.max(2, numUniqueKeys / divisor)
    } else {
      batchSizeStr.toInt
    }
    
    // Some warning
    if (k < 2) {
      println(Console.RED + "[Warning] Bin-and-Sum requires BATCH_SIZE >= 2 to form bucket pairs!" + Console.RESET)
    }
    if (k >= N) {
      println(Console.YELLOW + "[Warning] BATCH_SIZE >= input size (N). Only 1 batch will be processed (Very slow)." + Console.RESET)
    }
    if (k < numUniqueKeys) {
      println(Console.YELLOW + "[Warning] BATCH_SIZE < numUniqueKeys. Keys will be split across multiple batches (Less efficient)." + Console.RESET)
    }
    
    val numBatches = (N + k - 1) / k
    (k, numBatches)
  }
}
