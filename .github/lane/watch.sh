#!/bin/bash
# watch.sh start: before the emulator boots. Samples its process, the runner's memory and disk every 2 s, records how each process
# ends (the kernel's process accounting) and keeps a core dump of the emulator on this runner.
# watch.sh report: prints what is known about how the emulator ended. The core dump holds the process's memory, so only the
# function names of its stacks are printed, and the dump is deleted here. It is never uploaded.
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
out="$RUNNER_TEMP/watch" cores=/mnt/lane-cores accounting=/var/log/lane-acct
mkdir -p "$out"
if [ "$1" = start ]; then
  echo "core_pattern was: $(cat /proc/sys/kernel/core_pattern)"
  sudo mkdir -p "$cores" && sudo chmod 1777 "$cores" && sudo sysctl -q -w "kernel.core_pattern=$cores/%p.%s.%E"
  # The emulator is started by a later step, so its limits are set on the processes that step comes from. 0x11 leaves shared
  # memory, where the guest's RAM can be, out of a dump.
  pid=$PPID
  while [ "$pid" -gt 1 ]; do
    if grep -q "Runner" "/proc/$pid/comm"; then sudo prlimit --core=unlimited:unlimited --pid "$pid"; echo 0x11 | sudo tee "/proc/$pid/coredump_filter" > /dev/null; fi
    pid=$(awk '/^PPid/{print $2}' "/proc/$pid/status")
  done
  sudo python3 -I "$here/ended.py" on "$accounting"
  # Shows below that both records work, on a process whose end is known.
  sudo prlimit --core=unlimited:unlimited --pid $$
  cp "$(command -v sleep)" "$out/lane-selftest"; "$out/lane-selftest" 30 & victim=$!; sleep 0.5; kill -SEGV "$victim"; wait "$victim" 2>/dev/null
  sudo python3 -I "$here/ended.py" show "$accounting" lane-selftest
  ls "$cores" | grep -q "lane-selftest$" && echo "A core dump is written" || echo "::warning::No core dump is written for a crash"
  sudo rm -f "$cores"/*lane-selftest
  df -h / /mnt | sed 1d; free -m | sed -n 2p
  setsid nohup bash -c 'while sleep 2; do
    pid=$(pgrep -f "[q]emu-system-x86_64" | head -1)
    echo "$(date -u +%T) emulator=${pid:-gone} rss_kb=$(awk "/VmRSS/{print \$2}" "/proc/${pid:-none}/status" 2>/dev/null) state=$(awk "/^State/{print \$2}" "/proc/${pid:-none}/status" 2>/dev/null) threads=$(ls "/proc/${pid:-none}/task" 2>/dev/null | wc -l) fds=$(ls "/proc/${pid:-none}/fd" 2>/dev/null | wc -l) available_kb=$(awk "/MemAvailable/{print \$2}" /proc/meminfo) disk_free=$(df --output=avail -h / | tail -1 | tr -d " ") mnt_free=$(df --output=avail -h /mnt | tail -1 | tr -d " ") load=$(cut -d" " -f1 /proc/loadavg)"
  done' > "$out/samples.txt" 2>/dev/null < /dev/null &
  echo $! > "$out/pid"
  exit 0
fi
kill -- "-$(cat "$out/pid")" 2>/dev/null
{
  echo "== How the emulator ended (signal 9 or exit 0 right at the end is the action stopping it)"
  sudo python3 -I "$here/ended.py" show "$accounting" $(grep -oE "emulator=[0-9]+" "$out/samples.txt" | cut -d= -f2 | sort -u) none
  echo "== Highest memory of the emulator, lowest free memory of the runner, kB"
  grep -v "emulator=gone" "$out/samples.txt" | sed 's/.*rss_kb=\([0-9]*\).*/\1/' | sort -n | tail -1
  sed 's/.*available_kb=\([0-9]*\).*/\1/' "$out/samples.txt" | sort -n | head -1
  echo "== Last samples with the emulator running, and now"
  grep -v "emulator=gone" "$out/samples.txt" | tail -20
  df -h / /mnt | sed 1d; free -m | sed -n 2p
  echo "== Kernel messages"
  sudo dmesg -T | grep -iE "out of memory|oom|killed process|segfault|trap|general protection|qemu|kvm" | tail -20
  echo "== Core dumps"
  found=$(sudo find "$cores" -type f ! -name "*lane-selftest" | head -3)
  if [ -n "$found" ]; then
    # Without the recommended libc6-dbg, which replaces the libc the emulator ran with, so that its names no longer fit.
    command -v gdb > /dev/null || { sudo apt-get update -qq && sudo apt-get install -y -qq --no-install-recommends gdb; } > /dev/null 2>&1
    while read -r core; do
      sudo ls -l "$core"
      program=$(basename "$core" | cut -d. -f3- | tr '!' /)
      # Function and library names only: no arguments, no locals, no memory, no command line.
      echo "-- The thread that crashed"
      sudo timeout 200 gdb -batch -nx -iex "set debug-file-directory /none" -x "$here/stack.py" "$program" "$core" 2>&1 < /dev/null |
        grep -E '^(signal|the address|instruction|pointers|   |Python|[A-Za-z.]*Error)' | cut -c1-300 | head -80
      echo "-- All threads, it first"
      sudo timeout 200 gdb -batch -nx -iex "set debug-file-directory /none" -ex "set print frame-arguments none" -ex "set print entry-values no" \
        -ex "thread apply all -ascending backtrace 12" "$program" "$core" 2>/dev/null < /dev/null |
        grep -E '^(Program terminated|Thread [0-9]+|#[0-9]+ )' | sed 's/ (.*) from / from /' | cut -c1-220 | head -250
    done <<< "$found"
  else echo none; fi
  sudo rm -rf "$cores"
} 2>&1 | tee "$out/report.txt"
