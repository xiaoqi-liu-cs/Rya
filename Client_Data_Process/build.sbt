name := "ClientProcessData"
version := "0.1.0"
scalaVersion := "2.12.17"

Compile / mainClass := Some("ClientDataProcess.Main")

fork := true
outputStrategy := Some(StdoutOutput)

// --- Configuration ---
// MODE can be "PRE" (PreProcess) or "AFTER" (AfterProcess)
//	PRE: generate "_Rya_Input.csv" & "_Rya_Mapping.csv"
// 	AFTER: use the "_Rya_Mapping.csv" to generate "_Final.csv"
// KEY_COLUMN_NAME indicates:
// 	PRE: which string keys (column) you want to convert to integer keys
// 	AFTER: which integer keys (column) you want to convert back to string keys
// MAPPING_FILE: generated from PRE mode, used for AFTER mode

// INPUT_FILE: can also be Enron_Email.csv or others from /Datasets

javaOptions ++= Seq(
  "-DMODE=PRE",
  
  "-DINPUT_FILE=pokec-relations.csv",
  "-DKEY_COLUMN_NAME=source_node",
  "-DMAPPING_FILE=Example_Rya_Mapping.csv" // Only works in AFTER mode
)
