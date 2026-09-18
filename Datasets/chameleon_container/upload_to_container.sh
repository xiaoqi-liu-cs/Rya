#!/usr/bin/env bash

python3 -m pip install --user python-swiftclient

set -euo pipefail

export OS_CLOUD=tacc

CONTAINER="NY Taxi"
DATA_DIR="$HOME/Rya/Datasets/processed_data"

FILES=(
  "yellow_tripdata_20152026_Rya_Input_2^20.csv"
  "yellow_tripdata_20152026_Rya_Input_2^21.csv"
  "yellow_tripdata_20152026_Rya_Input_2^22.csv"
  "yellow_tripdata_20152026_Rya_Input_2^23.csv"
  "yellow_tripdata_20152026_Rya_Input_2^24.csv"
  "yellow_tripdata_20152026_Rya_Input_2^25.csv"
  "yellow_tripdata_20152026_Rya_Input_2^26.csv"
  "yellow_tripdata_20152026_Rya_Input_2^27.csv"
  "yellow_tripdata_20152026_Rya_Input_2^28.csv"
  "yellow_tripdata_20152026_Rya_Input_2^29.csv"
  "yellow_tripdata_20112026_Rya_Input_2^30.csv"
  "Enron_Exploded_Rya_Input_2^20.csv"
  "Enron_Exploded_Rya_Input_2^21.csv"
  "Enron_Exploded_Rya_Input_2^22.csv"
  "Enron_Exploded_Rya_Input_2^23.csv"
  "Enron_Exploded_Rya_Input_2^24.csv"
  "Enron_Exploded_Rya_Input_2^25.csv"
  "Enron_Exploded_Rya_Input_2^26.csv"
  "Enron_Exploded_Rya_Input_2^27.csv"
  "pokec-relations_Rya_Input_2^24.csv"
  "pokec-relations_Rya_Input.csv"
)

SEGMENT_SIZE=$((4 * 1024 * 1024 * 1024))
SEGMENT_THREADS="${SEGMENT_THREADS:-8}"

STORAGE_URL="https://chi.tacc.chameleoncloud.org:7480/swift/v1/AUTH_635aa4bcb7c645f8b04d168fa3788d62"

echo "========================================"
echo "Chameleon Object Store Batch Upload"
echo "========================================"
echo "Container       : $CONTAINER"
echo "Data directory  : $DATA_DIR"
echo "Segment size    : $((SEGMENT_SIZE / 1024 / 1024 / 1024)) GiB"
echo "Segment threads : $SEGMENT_THREADS"
echo "File count      : ${#FILES[@]}"
echo

command -v openstack >/dev/null 2>&1 || { echo "ERROR: openstack not found" >&2; exit 1; }
command -v swift >/dev/null 2>&1 || { echo "ERROR: swift not found" >&2; exit 1; }

openstack container show "$CONTAINER" >/dev/null

TOKEN="$(openstack token issue -f value -c id)"
[[ -n "$TOKEN" ]] || { echo "ERROR: failed to obtain Keystone token" >&2; exit 1; }

TOTAL=${#FILES[@]}
INDEX=0

for BASENAME in "${FILES[@]}"; do
  INDEX=$((INDEX + 1))
  FILE="$DATA_DIR/$BASENAME"

  echo "============================================================"
  echo "[$INDEX/$TOTAL] Uploading: $BASENAME"
  echo "============================================================"

  if [[ ! -f "$FILE" ]]; then
    echo "ERROR: file not found: $FILE" >&2
    exit 1
  fi

  ls -lh "$FILE"
  echo

  time swift     --os-auth-token "$TOKEN"     --os-storage-url "$STORAGE_URL"     upload     --segment-size "$SEGMENT_SIZE"     --segment-threads "$SEGMENT_THREADS"     --use-slo     --object-name "$BASENAME"     "$CONTAINER"     "$FILE"

  echo
  echo "[OK] Finished: $BASENAME"
  echo
done

echo "============================================================"
echo "ALL UPLOADS COMPLETED"
echo "============================================================"
echo
openstack object list "$CONTAINER"
