#!/usr/bin/env bash
# Usage: ./pull_logs.sh [phone_serial] [dest_dir] [--clear]
#   ./pull_logs.sh                      -> pulls into ./raw_logs
#   ./pull_logs.sh 15311FDD4000DA raw_logs --clear   (also deletes the logs from the phone afterwards)
PHONE="${1:-15311FDD4000DA}"
DEST="${2:-raw_logs}"
SRC="/sdcard/Android/data/com.example.phonereceiver/files/logs"
mkdir -p "$DEST"
adb -s "$PHONE" pull "$SRC/." "$DEST/" || { echo "pull failed (is the phone plugged in / authorized?)"; exit 1; }
echo "Pulled $(ls "$DEST"/*.csv 2>/dev/null | wc -l | tr -d ' ') CSV files into $DEST"
if [ "$3" = "--clear" ]; then
  adb -s "$PHONE" shell "rm -f $SRC/*.csv" && echo "Cleared logs on phone"
fi
