package Rya

/**
 * Randomized test of OALLOC.runOALLOC (original OALLOC: dummies keyed by last_key, OSORT of reals and dummies,
 * partitions by key range) against a direct reference (2026-10-29). Reducer z must receive the reals whose key lies in
 * (last_key[z-1], last_key[z]], in key order and with their own records, then its dummies (key last_key[z], isDummy,
 * the shared empty record); the returned RealCnt must be the reals per reducer.
 *   OALLOC_SECURITY=lambda: every partition holds exactly C(lambda) pairs; RealCnt > C(lambda) must abort.
 *   OALLOC_SECURITY=off:    a partition holds its reals plus 0 .. n_r - C_z coin-flip dummies.
 * The inputs include reducers in the middle that get no real pair of this weaver, skewed keys, empty weavers, and
 * padded / recursive bitonic.
 *
 * Run: java -cp target/scala-2.12/Rya_Benchmark_OALLOC_Assembly.jar Rya.TestOALLOC [numCases]
 */
object TestOALLOC {

  private def reducerOf(key: Int, lastKey: Array[Int]): Int = {
    var z = 0
    while (z < lastKey.length - 1 && key > lastKey(z)) z += 1
    z
  }

  // maxDummies(z): exactly that many dummies (lambda) or at most that many (off).
  private def check(parts: Array[(Array[Int], Array[Boolean], Array[Array[String]])], counts: Array[Int],
                    keys: Array[Int], recs: Array[Array[String]], lastKey: Array[Int], maxDummies: Array[Int],
                    exact: Boolean): Boolean = {
    val r = lastKey.length
    val expected = Array.fill(r)(scala.collection.mutable.ArrayBuffer[(Int, String)]())
    for (i <- keys.indices) expected(reducerOf(keys(i), lastKey)) += ((keys(i), recs(i).mkString("|")))
    if (parts.length != r || counts.length != r) return false
    for (z <- 0 until r) {
      val (pk, pd, pr) = parts(z)
      val exp = expected(z).sorted
      val nReal = exp.length
      val nDummy = pk.length - nReal
      if (pd.length != pk.length || pr.length != pk.length || counts(z) != nReal) return false
      if (if (exact) nDummy != maxDummies(z) else nDummy < 0 || nDummy > maxDummies(z)) return false
      if (!(0 until nReal).forall(t => !pd(t) && pk(t) == exp(t)._1)) return false                   // reals first, in key order
      if (!(nReal until pk.length).forall(t => pd(t) && pk(t) == lastKey(z))) return false           // then dummies, key last_key(z)
      if ((0 until nReal).map(t => (pk(t), pr(t).mkString("|"))).sorted != exp) return false         // their own records
      if (!(nReal until pk.length).forall(t => pr(t).forall(_.isEmpty))) return false               // the empty record
    }
    true
  }

  def main(args: Array[String]): Unit = {
    val numCases = if (args.nonEmpty) args(0).toInt else 400
    val rnd = new scala.util.Random(2026L)
    sys.props.put("OSORT_ALGO", "bitonic")
    // LAMBDA is set per case below.
    var passed = 0; var failed = 0; var skipped = 0; var aborts = 0; var emptyMiddle = 0
    // runOALLOC prints n_r (and C(lambda)) once per call; silenced here.
    val sink = new java.io.PrintStream(new java.io.OutputStream { def write(b: Int): Unit = () })

    for (c <- 0 until numCases) {
      sys.props.put("BITONIC_VERSION", if (c % 2 == 0) "padded" else "recursive")
      sys.props.put("OALLOC_SECURITY", if (rnd.nextBoolean()) "lambda" else "off")
      // A small LAMBDA in a third of the cases, so that C(lambda) can be exceeded and the abort path is exercised.
      sys.props.put("LAMBDA", if (rnd.nextInt(3) == 0) "1" else "20")
      val r = 1 + rnd.nextInt(8)
      val w = 1 + rnd.nextInt(6)
      val k = 1 + rnd.nextInt(300)
      val nw0 = rnd.nextInt(3000)
      val skewed = rnd.nextBoolean()
      val keys0 = Array.fill(nw0)(if (skewed) math.min(k - 1, (k * math.pow(rnd.nextDouble(), 3)).toInt) else rnd.nextInt(k))
      // Half of the cases carve a hole: a key range this weaver holds no pair of (other weavers do, below), so a
      // reducer in the middle can get no real pair of this weaver.
      val hole = if (rnd.nextBoolean()) { val a = rnd.nextInt(k); (a, a + 1 + rnd.nextInt(math.max(1, k / 3))) } else (0, 0)
      val keys = keys0.filter(x => x < hole._1 || x >= hole._2)
      val recs = keys.zipWithIndex.map { case (x, i) => Array(x.toString, s"v$i") }
      val local = new Array[Int](k)
      keys.foreach(x => local(x) += 1)
      // The other weavers: (w - 1) times this weaver's counts (as in the benchmark), or in half of the cases random
      // shares around them (this weaver can then hold more than 1/w of a reducer, and must abort past C(lambda));
      // plus keys this weaver does not hold.
      val randomShares = rnd.nextBoolean()
      val global = Array.tabulate(k)(x =>
        (if (randomShares) local(x) + (1 until w).map(_ => rnd.nextInt(2 * local(x) + 1)).sum else local(x) * w) +
        (if (x >= hole._1 && x < hole._2) 1 + rnd.nextInt(60) else if (rnd.nextInt(3) == 0) rnd.nextInt(40) else 0))
      val label = s"case $c (r=$r, w=$w, k=$k, n_w=${keys.length}, security=${OALLOC.security}, bitonic=${sys.props("BITONIC_VERSION")})"
      if (global.sum == 0) skipped += 1
      else {
        val alpha = 1.5 + rnd.nextDouble() * 2.5
        val nr = math.ceil(alpha * global.sum / r).toInt
        try {
          val (_, lk, dArr, rc) = OALLOC.computeNextFit(local, global, r, nr)
          val quota = OALLOC.pairQuotaLambda(nr, w, OALLOC.lambda)
          val maxDummies = if (OALLOC.lambdaOn) rc.map(quota - _) else dArr
          if ({ val last = rc.lastIndexWhere(_ > 0); (0 until last).exists(rc(_) == 0) }) emptyMiddle += 1
          try {
            val (counts, parts) = Console.withOut(sink) { OALLOC.runOALLOC(keys, recs, local, global, r, w, alpha, 2, null) }
            if (OALLOC.lambdaOn && rc.exists(_ > quota)) { failed += 1; println(Console.RED + s"[X] $label: no abort although RealCnt > C(lambda)" + Console.RESET) }
            else if (check(parts, counts, keys, recs, lk, maxDummies, OALLOC.lambdaOn)) passed += 1
            else { failed += 1; println(Console.RED + s"[X] $label" + Console.RESET) }
          } catch {
            case e: IllegalStateException if e.getMessage.contains("quota") =>
              if (OALLOC.lambdaOn && rc.exists(_ > quota)) aborts += 1
              else { failed += 1; println(Console.RED + s"[X] $label: unexpected abort" + Console.RESET) }
          }
        } catch {
          case e: IllegalArgumentException if e.getMessage.contains("ALPHA") => skipped += 1
        }
      }
    }

    println(s"\nTestOALLOC: $passed passed, $failed failed, $aborts correct aborts (RealCnt > C(lambda)), " +
            s"$skipped skipped (alpha too small / empty input) of $numCases cases; $emptyMiddle cases had an empty middle reducer")
    if (failed > 0) sys.exit(1)
  }
}
