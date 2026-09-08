# ClientDataProcess Tool

## Purpose
Rya protocol strictly requires the selected keys to be **integer keys**, if the keys of the input are **string keys**, we will need this Step0 to convert them (for example: Enron Email Dataset). 

Moreover, the Pre-Process and After-Process steps are strictly performed on the **Client side** to guarantee complete obliviousness and performance on the untrusted Server. This standalone Scala project is designed for processing data *before* running the protocol, completely separating the Client-Side cryptography/mapping logic from the Server-Side computation logic.

## How to Run
Dynamic naming is supported by `baseName=Example` in `build.sbt`

### Step 1: PreProcess (Run by Client) (MODE=PRE)
- **Input**: `Example.csv` or `enron_spam_data_cleaned.csv` (From `Datasets` directory)
- **Logic**: Extracts the key column, maps unique values to `0...k-1` (0 to numUniqueKeys).
- **Output**: 
    - `Example_Rya_Input.csv`: Full records with integer keys (use this for Step 1).
    - `Example_Rya_Mapping.csv`: The key to ID translation table.

### Step 2: Server Computation (Run by Server)
Upload `Example_Rya_Input.csv` to the main RYA project, and run RYA protocol.
The Server calculates and returns `Output.txt`.

### Step 3: AfterProcess (Run by Client) (MODE=AFTER)
- **Input**: `Output.txt` and `Example_Rya_Mapping.csv`.
- **Logic**: Replaces integer IDs back with original string keys.
- **Output**: `Output_Final.csv`.

## 🚀 Configuration (`build.sbt`)
- MODE can be "PRE" (PreProcess) or "AFTER" (AfterProcess)
 - PRE: generate "_Rya_Input.csv" & "_Rya_Mapping.csv"
 - AFTER: use the "_Rya_Mapping.csv" to generate "_Final.csv"
- DKEY_COLUMN_NAME indicates:
 - PRE: which string keys (column) you want to convert to integer keys
 - AFTER: which integer keys (column) you want to convert back to string keys
- DMAPPING_FILE: generated from PRE mode, used for AFTER mode
```bash
javaOptions ++= Seq(
  "-DMODE=PRE",
  
  "-DINPUT_FILE=Example.csv",
  "-DKEY_COLUMN_NAME=From",
  "-DMAPPING_FILE=Enron_Rya_Mapping.csv" // Only works in AFTER mode
)
```

## 🏃 Run
```bash
sbt run
```
