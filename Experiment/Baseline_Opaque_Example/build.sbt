name := "Opaque_ColumnSort_Walkthrough"
version := "0.1.0"
scalaVersion := "2.12.17"

Compile / mainClass := Some("Opaque.Main")

// --- Configuration ---

// Enable forking to pass Java options
fork := true

// Avoid the [info]'s
outputStrategy := Some(StdoutOutput)

// Configure the INTRA-MACHINE sort (Opaque Sec. 5.1.1). This is the ONLY tunable part of Opaque:
//     1. "QuickSortWhole" - Sec. 5.1.1 first branch. The whole column fits inside the oblivious
//        memory (OM), so ONE quicksort does it.
//     2. "IntraSort"      - Sec. 5.1.1 second branch. The column does NOT fit in the OM, so it is
//        cut into OM-sized blocks, each block is quicksorted inside the OM, and a bitonic sorting
//        network is run OVER THE BLOCKS. Each comparator loads two blocks, merges them in one scan,
//        and splits them back. Cost n*log2(k)*(log2(k)+1)/2 for k blocks. k = 1 degenerates to
//        QuickSortWhole. Driven by OM_SIZE_RECORDS 
//     3. "OsortWhole"     - Assume the memory access patterns can be observed inside the OM, fit
// 	      the whole column into the OM/EPC, run OSORT(bitonic sort).
//
// Configure the oblivious memory (Opaque Sec. 3.2). ONE knob:
//     OM_SIZE_RECORDS - how many records the OM holds. 0 = it holds a whole column, which makes
//                       IntraSort behave exactly like QuickSortWhole. A comparator holds TWO
//                       blocks at once (Sec. 5.1.1), so one block is OM_SIZE_RECORDS / 2.
// Configure the shuffle geometry:
//     NUM_WORKERS (s) - number of column sort partitions == number of reducers.
//                       r is then derived: the smallest multiple of lcm(s,2) that is at least
//                       ceil(N/s) and at least 2(s-1)^2.

javaOptions ++= Seq(
  "-DINPUT_FILE=Example.csv",
  "-DKEY_COLUMN_NAME=column0",

  "-DNUM_WORKERS=4",              // s. With N=32 this gives r=20, a 4 x 20 matrix.
                                  // the smallest multiple of lcm(s,2) that is >= ceil(N/s) = 8 and >= 2(s-1)^2 = 18.

  "-DOPAQUE_LOCAL_SORT=IntraSort", // Method Options: "QuickSortWhole", "IntraSort", or "OsortWhole"
  "-DOM_SIZE_RECORDS=8",          // the OM holds 8 records -> one block is 4

  "-DVERBOSE_SORT=true",          // print the inside of the intra-machine sort for column 0
  "-DRUN_AGGREGATION=true"        // also run Sec. 5.2.2's oblivious aggregation on the output
)
