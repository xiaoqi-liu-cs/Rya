package Rya

/**
 * Randomized test of OALLOC (SAMPLING=false) and OALLOCSampling with SampledHistogram.realCountsPerReducer
 * (SAMPLING=true) against a direct reference (2026-10-29, original OALLOC: dummies keyed by LastKey, OSORT of reals and
 * dummies, partitions by key range). Reducer z must receive exactly quota(z) pairs: the reals whose key lies in
 * (last_key[z-1], last_key[z]], in key order and with their own records, then dummies (key Int.MaxValue, filler bytes,
 * a distinct object each); the RealCnt must be the reals per reducer. RealCnt > quota must abort.
 * The inputs include reducers in the middle that get no real pair of this weaver, skewed keys, empty weavers,
 * OALLOC_SECURITY off / lambda, and padded / recursive bitonic.
 *
 * Run: java -cp target/scala-2.12/RyaJobs.jar Rya.TestOALLOC [numCases]
 */
object TestOALLOC {

  private val W = 32   // record width (FixedLengthText)

  private def reducerOf(key: Int, lastKey: Array[Int]): Int = {
    var z = 0
    while (z < lastKey.length - 1 && key > lastKey(z)) z += 1
    z
  }

  private def str(b: Array[Byte]): String = new String(b, "ISO-8859-1")

  private def check(parts: Array[(Array[Int], Array[Array[Byte]])], counts: Array[Int], keys: Array[Int],
                    recs: Array[Array[Byte]], lastKey: Array[Int], quotas: Array[Int]): Boolean = {
    val r = lastKey.length
    val filler = FixedLengthText.filler(2, W)
    val expected = Array.fill(r)(scala.collection.mutable.ArrayBuffer[(Int, String)]())
    for (i <- keys.indices) expected(reducerOf(keys(i), lastKey)) += ((keys(i), str(recs(i))))
    if (parts.length != r || counts.length != r) return false
    for (z <- 0 until r) {
      val (pk, pr) = parts(z)
      val exp = expected(z).sorted
      val nReal = exp.length
      if (pk.length != quotas(z) || pr.length != quotas(z) || counts(z) != nReal) return false
      if (!(0 until nReal).forall(t => pk(t) == exp(t)._1)) return false              // reals first, in key order
      if (!(nReal until quotas(z)).forall(t => pk(t) == Int.MaxValue)) return false   // then dummies
      if ((0 until nReal).map(t => (pk(t), str(pr(t)))).sorted != exp) return false   // their own records
      val dummies = (nReal until quotas(z)).map(pr(_))
      if (!dummies.forall(d => java.util.Arrays.equals(d, filler))) return false
      val ids = new java.util.IdentityHashMap[Array[Byte], java.lang.Boolean]()
      dummies.foreach(d => ids.put(d, java.lang.Boolean.TRUE))
      if (ids.size != dummies.length) return false                                    // a fresh filler each
    }
    true
  }

  def main(args: Array[String]): Unit = {
    val numCases = if (args.nonEmpty) args(0).toInt else 400
    val rnd = new scala.util.Random(2026L)
    sys.props.put("LAMBDA", "40")
    sys.props.put("OSORT_ALGO", "bitonic")
    var passed = 0; var failed = 0; var skipped = 0; var aborts = 0; var emptyMiddle = 0

    def keysFor(nw: Int, k: Int): Array[Int] = {
      val skewed = rnd.nextBoolean()
      Array.fill(nw)(if (skewed) math.min(k - 1, (k * math.pow(rnd.nextDouble(), 3)).toInt) else rnd.nextInt(k))
    }
    def hasEmptyMiddle(cnt: Array[Int]): Boolean = {
      val lastUsed = cnt.lastIndexWhere(_ > 0)
      (0 until lastUsed).exists(cnt(_) == 0)
    }
    def fail(msg: String): Unit = { failed += 1; println(Console.RED + "[X] " + msg + Console.RESET) }

    for (c <- 0 until numCases) {
      sys.props.put("BITONIC_VERSION", if ((c / 2) % 2 == 0) "padded" else "recursive")
      sys.props.put("OALLOC_SECURITY", if (rnd.nextBoolean()) "lambda" else "off")
      val lam = OALLOC.lambda
      val r = 1 + rnd.nextInt(8)
      val w = 1 + rnd.nextInt(6)
      val wIdx = rnd.nextInt(w)
      val k = 1 + rnd.nextInt(300)
      val nw0 = rnd.nextInt(3000)
      val keys0 = keysFor(nw0, k)
      // Half of the cases carve a hole: a key range this weaver holds no pair of (other weavers do, below), so a
      // reducer in the middle can get no real pair of this weaver.
      val hole = if (rnd.nextBoolean()) { val a = rnd.nextInt(k); (a, a + 1 + rnd.nextInt(math.max(1, k / 3))) } else (0, 0)
      val keys = keys0.filter(x => x < hole._1 || x >= hole._2)
      val recs = keys.zipWithIndex.map { case (x, i) => FixedLengthText.encode(Array(x.toString, s"v$i"), W) }
      val nw = keys.length
      val label = s"case $c (r=$r, w=$w, k=$k, n_w=$nw, security=${OALLOC.security}, " +
                  s"bitonic=${sys.props("BITONIC_VERSION")})"

      if (c % 2 == 0) {
        // ---------------- SAMPLING=false: OALLOC ----------------
        val local = new Array[Int](k)
        keys.foreach(x => local(x) += 1)
        // The other weavers: about (w - 1) times this weaver's counts, plus keys this weaver does not hold.
        val global = Array.tabulate(k)(x => local(x) * w +
          (if (x >= hole._1 && x < hole._2) 1 + rnd.nextInt(60) else if (rnd.nextInt(3) == 0) rnd.nextInt(40) else 0))
        val nGlobal = global.sum
        if (nGlobal == 0) skipped += 1
        else {
          val alpha = 1.5 + rnd.nextDouble() * 2.5
          val nr = math.ceil(alpha * nGlobal / r).toInt
          try {
            val (lk, rc) =
              if (OALLOC.lambdaOn) OALLOC.computeNextFitCapacity(local, global, r, nr)
              else OALLOC.computeNextFit(local, global, r, w, nr)
            val quotas = OALLOC.quotasFor(nr, OALLOC.pairQuotaLambda(nr, w, lam), r, w, wIdx)
            if (hasEmptyMiddle(rc)) emptyMiddle += 1
            try {
              val (parts, counts) = OALLOC.runOALLOC(keys.zip(recs).iterator, local, global, r, w,
                                                     alpha, 2, W, nGlobal, wIdx, null)
              if (check(parts, counts, keys, recs, lk, quotas)) passed += 1 else fail(s"$label exact")
            } catch {
              case e: IllegalStateException if e.getMessage.contains("quota") =>
                if ((0 until r).exists(z => rc(z) > quotas(z))) aborts += 1 else fail(s"$label exact: unexpected abort")
            }
          } catch {
            case e: IllegalArgumentException if e.getMessage.contains("ALPHA") => skipped += 1
          }
        }
      } else {
        // ---------------- SAMPLING=true: realCountsPerReducer + OALLOCSampling ----------------
        // last_key as the sampled Next-Fit makes it: closed reducers first (strictly increasing, >= 0), then the
        // virtual keys of the open ones (the last reducer is never closed); cut points without keys between them
        // leave middle reducers empty. With a hole, put cut points inside it so that whole reducer ranges fall into it.
        val cutPool = if (hole._2 > hole._1 && rnd.nextBoolean()) (hole._1 until hole._2).toList else (0 until k + 3).toList
        val cuts = rnd.shuffle(cutPool).take(rnd.nextInt(r)).sorted.toArray
        val lastKey = Array.tabulate(r)(z => if (z < cuts.length) cuts(z) else SampledHistogram.virtualLastKey(r, z))
        val exp = new Array[Int](r)
        keys.foreach(x => exp(reducerOf(x, lastKey)) += 1)
        if (hasEmptyMiddle(exp)) emptyMiddle += 1
        // 3.4a: one linear scan of the unsorted keys must give the reference counts.
        val rc = SampledHistogram.realCountsPerReducer(keys, lastKey)
        if (!java.util.Arrays.equals(rc, exp)) fail(s"$label sampled: realCountsPerReducer ${rc.mkString(",")} vs ${exp.mkString(",")}")
        else {
          val slack = if (rnd.nextInt(8) == 0) -1 - rnd.nextInt(3) else rnd.nextInt(20)
          val perPair = math.max(1, exp.max + slack)
          val quotaTotal = perPair * w + rnd.nextInt(w)
          val quotas = OALLOC.quotasFor(quotaTotal, perPair, r, w, wIdx)
          val shouldAbort = (0 until r).exists(z => exp(z) > quotas(z))
          try {
            val parts = OALLOCSampling.runOALLOC(keys.zip(recs).iterator, lastKey, rc, quotaTotal,
                                                 perPair, r, w, 2, W, wIdx, null)
            if (shouldAbort) fail(s"$label sampled: no abort although RealCnt > quota")
            else if (check(parts, rc, keys, recs, lastKey, quotas)) passed += 1 else fail(s"$label sampled")
          } catch {
            case e: IllegalStateException if e.getMessage.contains("quota") =>
              if (shouldAbort) aborts += 1 else fail(s"$label sampled: unexpected abort: ${e.getMessage}")
          }
        }
      }
    }

    println(s"\nTestOALLOC: $passed passed, $failed failed, $aborts correct aborts (RealCnt > quota), " +
            s"$skipped skipped (alpha too small / empty input) of $numCases cases; $emptyMiddle cases had an empty middle reducer")
    if (failed > 0) sys.exit(1)
  }
}
