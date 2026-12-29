"""How processes ended, from the kernel's process accounting.

ended.py on <file>             starts recording (root)
ended.py show <file> <pid or name>... prints the end of these processes
"""
import ctypes
import os
import signal
import struct
import sys
import time

RECORD = struct.Struct("<BBH6If8H16s")  # struct acct_v3


def show(data, wanted):
    """By pid where it is known: the recorded name is that of the thread that ended last."""
    lines = []
    for at in range(0, len(data) - RECORD.size + 1, RECORD.size):
        flags, version, _, code, _, _, pid, _, started, lasted, *_, name = RECORD.unpack_from(data, at)
        name = name.split(b"\0")[0].decode(errors="replace")
        # 1: a fork that never became another program.
        if version & 0x0F != 3 or flags & 1 or not {str(pid), name} & set(wanted):
            continue
        number = code & 0x7F
        how = f"signal {number} ({signal.Signals(number).name if number in set(signal.Signals) else '?'})" if number else f"exit code {code >> 8 & 0xFF}"
        ended = time.strftime("%T", time.gmtime(started + lasted / 100))
        lines.append(f"{name} pid {pid}: {how}{', core dumped' if flags & 8 or code & 0x80 else ''}, about {ended} UTC after {lasted / 100:.0f} s")
    return lines


if __name__ == "__main__":
    if sys.argv[1] == "on":
        open(sys.argv[2], "a").close()
        if ctypes.CDLL(None, use_errno=True).acct(sys.argv[2].encode()):
            print("::warning::No process accounting:", os.strerror(ctypes.get_errno()))
    else:
        with open(sys.argv[2], "rb") as file:
            print("\n".join(show(file.read(), sys.argv[3:])) or "no record")
