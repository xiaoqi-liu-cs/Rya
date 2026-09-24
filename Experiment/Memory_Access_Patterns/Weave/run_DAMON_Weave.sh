#!/bin/bash
# Run with DAMON - in /DAMON_Experiment

# --------------------------------------------------------------------------------------------
# Initialize
# --------------------------------------------------------------------------------------------

# remove the limitation of Linux Perf
sudo sysctl -w kernel.perf_event_max_sample_rate=100000
sudo sysctl -w kernel.perf_cpu_time_max_percent=0
sudo sysctl -w kernel.perf_event_mlock_kb=2048

# clear damo
sudo damo stop || true
sudo rm *.data*

# ----------------------------------
# Global Variables
# ----------------------------------

# The class we are running (Weave's Histogram Creation using HashMap)
JAR_PATH=~/Desktop/Doubly_Oblivious_Map_Reduce/spark-weave-shuffle/target/scala-2.12/spark-weave-shuffle_2.12-0.1.0.jar
SPARK_JAR=$SPARK_HOME/examples/jars/spark-examples_2.12-3.2.2.jar

# Output for Weave's result
OUTPUT_DIR=~/Desktop/Doubly_Oblivious_Map_Reduce/spark-weave-shuffle/output_hist
# Where you want to store the DAMON result
DAMON_RESULT_DIR=../DAMON_Result

# Declare your Input
INPUT_DIR=/mnt/hgfs/VM_Shared_Data/New-Rya/Python_Generate_Data/data_benchmark
# Comma-separated input files
INPUT_FILES="identical_2^24Rows_2^20Keys_2Cols.csv,random_2^24Rows_2^20Keys_2Cols.csv"
# Number of repetitions you want to test
REPETITIONS=1

# Create the result directory if it doesn't exist
mkdir -p "$DAMON_RESULT_DIR"

# --------------------------------------------------------------------------------------------
# Core Execution Function
# --------------------------------------------------------------------------------------------
# Arguments: 
# $1: FILE_NAME (e.g., "input_100.txt")
run_damon() {
    local file_name=$1
    local data_file="$INPUT_DIR/$file_name"

    # Extract base name for output formatting (e.g., "input_100.txt" -> "100")
    local base_name=${file_name#input_}
    base_name=${base_name%.txt}

    # Inner loop for repetitions
    for (( i=1; i<=REPETITIONS; i++ )); do
        echo "================================================================="
        echo "Running: [File: $file_name] | [Run: $i]"
        echo "================================================================="
        
        sudo rm -rf "$OUTPUT_DIR"

        local data_out="${base_name}_${i}.data"
        local png_out="${base_name}_${i}.png"

        # <<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<
        # Wrap the entire execution command into a single string variable.
        # >>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>
        local Weave_cmd="$SPARK_HOME/bin/spark-submit \
          --class SparkMapReduceJobs \
          --master local[2] \
          --jars $SPARK_JAR \
          --conf spark.weave.batchSize=100 \
          --conf spark.weave.alpha=0.01 \
          --conf spark.weave.beta=0.1 \
          --conf spark.weave.fakePaddingStrategy=RepeatReal \
          $JAR_PATH \
          $data_file hist $OUTPUT_DIR 1"

        # Record DAMON data
        sudo damo record -s 1000 -a 10000 -u 100000 -o "$data_out" -- "$Weave_cmd"

        # Generate Heatmap (Only images)
        sudo damo report heatmap --input "$data_out" --output "$DAMON_RESULT_DIR/$png_out" --resol 500 500
        sudo rm -f "$data_out"
        # Sleep 5 s between each experiment
        sleep 5
        
        # clear damo
        sudo damo stop || true
        sudo rm *.data*
        # Sleep 2 s after clear damo
        sleep 2
    done
}

# --------------------------------------------------------------------------------------------
# Main Execution Loop
# --------------------------------------------------------------------------------------------
# Parse the comma-separated INPUT_FILES string into a bash array
IFS=',' read -r -a FILE_ARRAY <<< "$INPUT_FILES"

for file in "${FILE_ARRAY[@]}"; do
    run_damon "$file"
done

echo "All tests completed successfully. Heatmaps saved to $DAMON_RESULT_DIR."
