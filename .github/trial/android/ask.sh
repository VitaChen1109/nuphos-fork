#!/bin/bash
# Asks the running stack for `stored` or `desktop` and checks that it answers "asMeant": true.
set -euo pipefail
stack="$RUNNER_TEMP/stack"
touch "$stack/ask-$1"
for _ in $(seq "$2"); do [ -f "$stack/$1.json" ] && [ ! -f "$stack/ask-$1" ] && break; sleep 1; done
cat "$stack/$1.json"
python3 -I -c 'import json,sys; sys.exit(json.load(open(sys.argv[1]))["asMeant"] is not True)' "$stack/$1.json"
