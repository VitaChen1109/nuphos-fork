"""What the device log says about processes that ended during the tests. The whole log is not public; this picks what can be.

crashlog.py pick <whole log> <picked>   writes the lines to show; fails, with the reason, when the log does not cover the tests
crashlog.py check <status file>         fails unless the log was captured; says how the tests ended, which it does not judge

Picked, between the marks of device.sh: am_proc_died and am_kill, what lmkd killed, Zygote's line about a signal, and of our own app am_crash and every line
of an uncaught exception (AndroidRuntime) and of a native crash (DEBUG, without the registers).
"""
import pathlib
import re
import sys

LINE = re.compile(r"\S+ \S+ +(\d+) +(\d+) ([VDIWEF]) (.*?) *: (.*)")
OWN = re.compile(r"(?<![\w.])ai\.nuphos\.android(?!\w)")
SIGNALLED = re.compile(r"Process \d+ exited due to signal \d+(?: \([^()]*\))?")
FRAME = re.compile(r"\s*(?:at [\w.$/<>-]+\(|#\d+ pc [0-9a-f]+ )")
REGISTERS = re.compile(r"\s+(?:[re][a-z0-9]{1,2}|[xw]\d+|lr|sp|pc|pst|rip) +[0-9a-f]{8,16}\b")
TOP = "ai|com|org|net|io|dev|app|sh|me|co|cloud|internal|local|localhost|svc|lan|test|example"
HIDE = [
    (re.compile(r"\b[A-Za-z][A-Za-z0-9+.-]*://[^\s\"'<>)\]]*"), "<url>"),
    (re.compile(r"[\w.%+-]+@[\w-]+(?:\.[\w-]+)+"), "<email>"),
    (re.compile(r"(?i)\b(bearer|basic)\s+[\w.~+/=-]{6,}"), r"\1 <hidden>"),
    (re.compile(r"(?i)([\w-]*(?:token|secret|password|passwd|cookie|credential|authorization|api[_-]?key|session)[\w-]*[\"']?\s*[:=]\s*)"
                r"(?!<hidden>|(?:bearer|basic) <hidden>)(?:\"[^\"]*\"|'[^']*'|[^\s,;}\]]+)"), r"\1<hidden>"),
    (re.compile(r"\b(?:\d{1,3}\.){3}\d{1,3}\b"), "<address>"),
    # A host name. A package or class starts with one of these words instead of ending with it.
    (re.compile(rf"(?<![\w.$])(?!(?:ai|com|org|net|io|dev|java|javax|kotlin|kotlinx|android|androidx|dalvik)\.)(?:[\w-]+\.)+(?:{TOP})\b(?![.\w$])"), "<host>"),
]
# Only outside stack frames, whose names are as long. A word of 24 or more with a digit in it can be a key or an ID.
OPAQUE = re.compile(r"(?<![\w-])(?=[\w+/=-]*\d)[\w+/=-]{24,}")


def hide(text):
    for pattern, instead in HIDE:
        text = pattern.sub(instead, text)
    return text if FRAME.match(text) else OPAQUE.sub("<hidden>", text)


def pick(whole, picked):
    lines = pathlib.Path(whole).read_text(errors="replace").splitlines() if pathlib.Path(whole).is_file() else []
    parsed = [LINE.fullmatch(line) for line in lines]
    marks = [(i, m[5]) for i, m in enumerate(parsed) if m and m[4] == "lane-log" and m[5] in ("tests begin", "tests end")]
    names = [name for _, name in marks]
    why = ("" if names == ["tests begin", "tests end"] else "the device log is empty" if not lines else
           f"the device log does not cover the tests; its marks are {names}")
    first = marks[0][0] if names[:1] == ["tests begin"] else len(lines)
    last = marks[1][0] if not why else len(lines)
    keep, entries, open_entries = set(), [], {}
    for i in range(first, last):
        m = parsed[i]
        if not m:
            continue
        pid, tid, _, tag, text = m.groups()
        if tag in ("am_proc_died", "am_kill", "killinfo") or tag == "am_crash" and OWN.search(text):
            keep.add(i)
        elif tag in ("lmkd", "lowmemorykiller") and re.search(r"\bkill", text, re.I):
            keep.add(i)
        elif tag == "Zygote" and SIGNALLED.fullmatch(text):
            keep.add(i)
        elif tag in ("AndroidRuntime", "DEBUG"):
            key = (pid, tid, tag)
            if text.startswith(("FATAL EXCEPTION", "*** FATAL EXCEPTION", "*** *** ***")):
                open_entries[key] = {"lines": [], "own": False}
                entries.append(open_entries[key])
            entry = open_entries.get(key)
            if entry:
                entry["lines"].append(i)
                who = re.match(r"Process: (\S+?),", text) if tag == "AndroidRuntime" else re.search(r">>> (\S+) <<<", text)
                if who and OWN.match(who[1]):
                    entry["own"] = True
    for entry in entries:
        if entry["own"]:
            keep.update(i for i in entry["lines"] if not (parsed[i][4] == "DEBUG" and REGISTERS.match(parsed[i][5])))
    out = [lines[i][:parsed[i].start(5)] + hide(parsed[i][5]) for i in sorted(keep)]
    if not out:
        out = ["No process end in the part of the log there is." if why else "No process end in the whole log of the tests."]
    pathlib.Path(picked).write_text("\n".join(out) + "\n")
    print(why or "ok")
    return bool(why)


def check(status):
    file = pathlib.Path(status)
    said = dict(line.split(": ", 1) for line in file.read_text().splitlines()) if file.is_file() else {}
    print("tests:", said.get("tests", "did not start"))
    log = said.get("device log", "was not recorded, because the tests did not start")
    print("device log:", log)
    if log != "ok":
        print(f"::error::The device log was not captured, which says nothing about the tests: {log}")
    return log != "ok"


sys.exit({"pick": pick, "check": check}[sys.argv[1]](*sys.argv[2:]))
