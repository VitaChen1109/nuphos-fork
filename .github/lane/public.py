"""Everything a run uploads is public. Fails, and names the file but not the value, when something in a directory is not fit for it.

public.py <dir> [<dir whose *.json hold the stack's sign-ins>]
public.py mask <dir>   prints the runner's command that hides those sign-ins in the log
"""
import json
import pathlib
import re
import sys

KINDS = {".xml", ".txt", ".log", ".json", ".tsv", ".sarif", ".png"}
SECRET = re.compile(rb"eyJ[\w-]{10,}\.[\w-]{10,}\.|-----BEGIN [A-Z ]*PRIVATE KEY|\bgh[pousr]_\w{20,}|github_pat_\w{20,}|\bsk-[\w-]{20,}|"
                    rb"\bA(?:KIA|SIA)[A-Z0-9]{16}\b|\bAIza[\w-]{35}|\bxox[abprs]-[\w-]{10,}|(?i:authorization|cookie)\s*[:=]\s*\S{8,}|(?i:bearer)\s+[\w.~+/-]{16,}")


def values(node, key=""):
    if isinstance(node, dict):
        for k, v in node.items():
            yield from values(v, k)
    elif isinstance(node, list):
        for v in node:
            yield from values(v, key)
    elif isinstance(node, str) and len(node) >= 12 and re.search(r"token|secret|password|cookie|credential|apikey", key, re.I):
        yield node


def sign_ins(directory):
    found = set()
    for file in pathlib.Path(directory).glob("*.json"):
        found.update(values(json.loads(file.read_text())))
    return found


if sys.argv[1] == "mask":
    for value in sign_ins(sys.argv[2]):
        print(f"::add-mask::{value}")
    sys.exit()
known = [v.encode() for v in (sign_ins(sys.argv[2]) if len(sys.argv) > 2 else ())]
wrong = 0
files = [f for f in pathlib.Path(sys.argv[1]).rglob("*") if f.is_file()]
for file in files:
    data = file.read_bytes()
    why = ("not a kind of file this uploads" if file.suffix not in KINDS or file.is_symlink() else
           "a program or a memory dump" if data[:4] in (b"\x7fELF", b"MDMP") else
           "larger than 25 MB" if len(data) > 25_000_000 else
           "holds a sign-in of the stack" if any(v in data for v in known) else
           "looks like it holds a credential" if file.suffix != ".png" and SECRET.search(data) else "")
    if why:
        wrong += 1
        print(f"::error::{file.name}: {why}")
print(f"{len(files)} files looked at, {wrong} not fit to be public. Pictures are not read: look at them.")
sys.exit(bool(wrong))
