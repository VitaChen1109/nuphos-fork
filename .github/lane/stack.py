"""gdb script: where the thread that crashed was, without printing its memory.

Frame 0 can be in memory without symbols, where gdb cannot walk the stack. So the words on the stack that point into a program or
library are listed too, as names and offsets: they hold the callers, and also leftovers of earlier calls.
"""
import os
import re

import gdb


def out(command):
    try:
        return gdb.execute(command, to_string=True)
    except gdb.error as problem:
        return f"({problem})"


def number(expression):
    return int(gdb.parse_and_eval(expression).cast(gdb.lookup_type("unsigned long")))


files, sections = [], []
for line in out("info proc mappings").splitlines():
    part = re.match(r"\s*(0x\w+)\s+(0x\w+)\s+0x\w+\s+(0x\w+)\s+(?:[rwxps-]+\s+)?(/.*)", line)
    if part:
        files.append((int(part[1], 16), int(part[2], 16), int(part[3], 16), os.path.basename(part[4])))
for line in out("maintenance info sections -all-objects").splitlines():
    part = re.search(r"(0x\w+)->(0x\w+) at 0x\w+: load\w* (.*)", line)
    if part:
        sections.append((int(part[1], 16), int(part[2], 16), "executable" if "CODE" in part[3] else "not executable"))


def place(address):
    for start, end, offset, name in files:
        if start <= address < end:
            symbol = re.match(r"(.*) in section", out(f"info symbol {address:#x}"))
            return f"{name}+{address - start + offset:#x}" + (f" {symbol[1]}" if symbol else "")
    return None


pc, sp = number("$pc"), number("$sp")
kind = next((kind for start, end, kind in sections if start <= pc < end), "not in the dump")
print(f"signal {number('$_siginfo.si_signo')} code {number('$_siginfo.si_code')}, thread {gdb.selected_thread().num} of {len(gdb.selected_inferior().threads())}")
address = number("$_siginfo._sifields._sigfault.si_addr")
print("the address it could not use:", "its own instruction" if address == pc else "near null" if address < 65536 else place(address) or "memory of no file")
print("instruction in:", place(pc) or f"memory of no file, {kind}")
print("pointers into programs and libraries on its stack, nearest first:")
word, shown = gdb.lookup_type("unsigned long").pointer(), 0
for at in range(sp, sp + 8 * 1500, 8):
    try:
        found = place(int(gdb.Value(at).cast(word).dereference()))
    except gdb.error:
        break
    if found:
        print("  ", found)
        shown += 1
        if shown == 60:
            break
