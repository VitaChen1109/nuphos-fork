#!/bin/bash
# ask.sh <name> <seconds>: asks the item's running stack a question. It touches ask-<name>; the stack writes <name>.json with
# "asMeant" and what it found, then removes ask-<name>.
set -euo pipefail
touch "$E2E_ARTIFACTS/ask-$1"
for _ in $(seq "$2"); do [ -f "$E2E_ARTIFACTS/$1.json" ] && [ ! -f "$E2E_ARTIFACTS/ask-$1" ] && break; sleep 1; done
if [ ! -f "$E2E_ARTIFACTS/$1.json" ]; then echo "$1: no answer within $2 s"; exit 1; fi
cp "$E2E_ARTIFACTS/$1.json" "$RUNNER_TEMP/live/"
python3 -I -c 'import json,sys; ok = json.load(open(sys.argv[1]))["asMeant"] is True; print(sys.argv[2], "as meant" if ok else "NOT as meant"); sys.exit(not ok)' "$E2E_ARTIFACTS/$1.json" "$1"
