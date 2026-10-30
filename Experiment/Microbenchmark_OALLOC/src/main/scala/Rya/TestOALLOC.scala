package Rya

/**
 * Randomized test of OALLOC.runOALLOC against a direct reference (2026-10-29; the microbenchmark's counterpart of
 * Rya_Jobs' TestOALLOC). Reducer z must receive exactly quota(z) pairs: the reals whose key lies in
 * (last_key[z-1], last_key[z]], in key order and with their own records, then dummies (key Int.MaxValue, isDummy, the
 * shared empty record); the returned RealCnt must be the reals per reducer. RealCnt > quota must abort.
 * The inputs include reducers in the middle that get no real pair of this weaver, skewed keys, empty weavers,
 * OALLOC_SECURITY off / lambda, and padded / recursive bitonic.
 *
 * Run: java -cp target/scala-2.12/Rya_Benchmark_OALLOC_Assembly.jar Rya.TestOALLOC [numCases]
 */
object TestOALLOC {

  private def reducerOf(key: Int, lastKey: Array[Int]): Int = {
    var z = 0
    while (z < lastKey.length - 1 && key > lastKey(z)) z += 1
    z
  }

  private def check(parts: Array[(Array[Int], Array[Boolean], Array[Array[String]])], counts: Array[Int],
                    keys: Array[Int], recs: Array[Array[String]], lastKey: Array[Int], quotas: Array[Int]): Boolean = {
    val r = lastKey.length
    val expected = Array.fill(r)(scala.collection.mutable.ArrayBuffer[(Int, String)]())
    for (i <- keys.indices) expected(reducerOf(keys(i), lastKey)) += ((keys(i), recs(i).mkString("|")))
    if (parts.length != r || counts.length != r) return false
    for (z <- 0 until r) {
      val (pk, pd, pr) = parts(z)
      val exp = expected(z).sorted
      val nReal = exp.length
      if (pk.length != quotas(z) || pd.length != quotas(z) || pr.length != quotas(z) || counts(z) != nReal) return false
      if (!(0 until nReal).forall(t => !pd(t) && pk(t) == exp(t)._1)) return false                   // reals first, in key order
      if (!(nReal until quotas(z)).forall(t => pd(t) && pk(t) == Int.MaxValue)) return false          // then dummies
      if ((0 until nReal).map(t => (pk(t), pr(t).mkString("|"))).sorted != exp) return false         // their own records
      if (!(nReal until quotas(z)).forall(t => pr(t).forall(_.isEmpty))) return false                 // the empty record
    }
    true
  }

  def main(args: Array[String]): Unit = {
    val numCases = if (args.nonEmpty) args(0).toInt else 400
    val rnd = new scala.util.Random(2026L)
    sys.props.put("OSORT_ALGO", "bitonic")
    sys.props.put("LAMBDA", "20")
    var passed = 0; var failed = 0; var skipped = 0; var aborts = 0; var emptyMiddle = 0
    // runOALLOC prints n_r and the quotas once per call; silenced here.
    val sink = new java.io.PrintStream(new java.io.OutputStream { def write(b: Int): Unit = () })

    for (c <- 0 until numCases) {
      sys.props.put("BITONIC_VERSION", if (c % 2 == 0) "padded" else "recursive")
      sys.props.put("OALLOC_SECURITY", if (rnd.nextBoolean()) "lambda" else "off")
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
      // shares around them (this weaver can then hold more than 1/w of a reducer, and must abort past its quota);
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
          val (_, lk, _, rc) = OALLOC.computeNextFit(local, global, r, nr)
          val quotas = OALLOC.quotasFor(nr, OALLOC.pairQuotaLambda(nr, w, OALLOC.lambda), r, w, 0)
          if ({ val last = rc.lastIndexWhere(_ > 0); (0 until last).exists(rc(_) == 0) }) emptyMiddle += 1
          try {
            val (counts, parts) = Console.withOut(sink) { OALLOC.runOALLOC(keys, recs, local, global, r, w, alpha, 2, null) }
            if (check(parts, counts, keys, recs, lk, quotas)) passed += 1
            else { failed += 1; println(Console.RED + s"[X] $label" + Console.RESET) }
          } catch {
            case e: IllegalStateException if e.getMessage.contains("quota") =>
              if ((0 until r).exists(z => rc(z) > quotas(z))) aborts += 1
              else { failed += 1; println(Console.RED + s"[X] $label: unexpected abort" + Console.RESET) }
          }
        } catch {
          case e: IllegalArgumentException if e.getMessage.contains("ALPHA") => skipped += 1
        }
      }
    }

    println(s"\nTestOALLOC: $passed passed, $failed failed, $aborts correct aborts (RealCnt > quota), " +
            s"$skipped skipped (alpha too small / empty input) of $numCases cases; $emptyMiddle cases had an empty middle reducer")
    if (failed > 0) sys.exit(1)
  }
}
