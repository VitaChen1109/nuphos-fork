#!/bin/bash
# watch.sh start: samples the emulator process and the runner's memory and disk every 2 s, until `watch.sh report`.
# watch.sh report: prints what is known about an emulator process that went away by itself.
set -uo pipefail
out="$RUNNER_TEMP/watch"; mkdir -p "$out"
if [ "$1" = start ]; then
  setsid nohup bash -c 'while sleep 2; do
    pid=$(pgrep -f "[q]emu-system-x86_64" | head -1)
    echo "$(date -u +%T) emulator=${pid:-gone} rss_kb=$(awk "/VmRSS/{print \$2}" "/proc/${pid:-none}/status" 2>/dev/null) threads=$(ls "/proc/${pid:-none}/task" 2>/dev/null | wc -l) fds=$(ls "/proc/${pid:-none}/fd" 2>/dev/null | wc -l) available_kb=$(awk "/MemAvailable/{print \$2}" /proc/meminfo) disk_free=$(df --output=avail -h / | tail -1 | tr -d " ") load=$(cut -d" " -f1 /proc/loadavg)"
  done' > "$out/samples.txt" 2>/dev/null < /dev/null &
  echo $! > "$out/pid"
  exit 0
fi
kill -- "-$(cat "$out/pid")" 2>/dev/null
echo "== Highest memory of the emulator, lowest free memory of the runner"
grep -v "emulator=gone" "$out/samples.txt" | sed 's/.*rss_kb=\([0-9]*\).*/\1/' | sort -n | tail -1
sed 's/.*available_kb=\([0-9]*\).*/\1/' "$out/samples.txt" | sort -n | head -1
echo "== Last samples with the emulator running"
grep -v "emulator=gone" "$out/samples.txt" | tail -25
echo "== Kernel messages"
sudo dmesg -T | grep -iE "out of memory|oom|killed process|segfault|trap|general protection|qemu|kvm" | tail -20
echo "== Crash reports"
# Only their readable summary: a raw dump holds the process's memory, so it is not uploaded.
dumps=$(find /tmp/android-runner /tmp/android-"$USER" -name "*.dmp" 2>/dev/null | sort -u)
ls -lR /tmp/android-runner 2>/dev/null | head -30
if [ -n "$dumps" ]; then
  cargo install --quiet --locked minidump-stackwalk > "$out/install.txt" 2>&1 || tail -5 "$out/install.txt"
  for dump in $dumps; do echo "-- $dump"; "$HOME/.cargo/bin/minidump-stackwalk" --brief "$dump" 2>/dev/null | head -70; done
else echo "none"; fi
