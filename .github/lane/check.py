"""Reads an item and checks what its run really did. Every check fails on nothing, on a missing test and on an unlisted skip.

check.py plan <item dir>                             validates item.json, prints the job outputs
check.py list <item dir> related|unit|device         test classes or names, as the test runners take them
check.py proof <item dir> unit|device <results>      on the base: exactly the listed tests ran, and exactly the listed ones failed
check.py unit <item dir> <results> <source dir>...   on the head: every @Test in the sources ran and passed
check.py device <item dir> <listing> <results>       on the head: every test the app itself listed ran and passed
check.py total <item dir> <related dir>              the shards together are the whole list, with every class and new test in it
check.py lint <base.sarif> <head.sarif>              the head adds no lint issue
check.py scenario <item dir>                         puts the item's E2E files into the checkout, prints the names of its scripts
check.py asks <item dir> base|head                   the questions for the running stack, each with its seconds
check.py e2e <item dir> base|head <output dir> <device log>
                                                     every phase, fact, answer and picture of that side is there and as meant,
                                                     and our own app neither crashed nor stopped responding
check.py verdict <item dir>                          the table; anything that failed or did not run fails it (RESULTS: needs as JSON)
"""
import collections
import json
import os
import pathlib
import re
import shutil
import struct
import sys
import xml.etree.ElementTree as ET

ASSERTIONS = ("java.lang.AssertionError", "junit.framework.AssertionFailedError", "org.junit.ComparisonFailure",
              "junit.framework.ComparisonFailure", "kotlin.AssertionError")
PACKAGE = "ai.nuphos.android."
TEST = re.compile(r"ai\.nuphos\.android\.[\w.]+#\w+")
CLASS = re.compile(r"ai\.nuphos\.android\.[\w.]+")
FILE = re.compile(r"[\w][\w.-]*")
problems = []


def bad(text):
    problems.append(text)
    print("PROBLEM", text)


def full(name):
    return name if name.startswith(PACKAGE) else PACKAGE + name


def names(values):
    return [full(v) for v in values]


def item(directory):
    raw = json.loads((pathlib.Path(directory) / "item.json").read_text())
    prove = raw.get("prove") or {}
    out = {"base": raw["base"], "head": raw["head"], "files": prove.get("files", []), "patch": prove.get("patch", ""),
           "e2e": raw.get("e2e"), "skipped": names(raw.get("skipped", [])), "shards": raw.get("shards", 4)}
    for kind in ("unit", "device"):
        listed = prove.get(kind) or {}
        out[kind] = {"fail": names(listed.get("fail", [])), "pass": names(listed.get("pass", []))}
    new = [t.split("#")[0] for t in out["device"]["fail"] + out["device"]["pass"]]
    # The new device tests have to pass on the head as well, so their classes are always among the related ones.
    out["related"] = sorted({*names(raw.get("related", [])), *new})
    return out


def sides(e2e):
    """The E2E runs of an item. The base runs only when the item says what it has to show there."""
    if not e2e:
        return {}
    return {"base": e2e["base"], "head": e2e} if "base" in e2e else {"head": e2e}


def expected(e2e, side):
    return sides(e2e).get(side, {}).get("expect", {})


def cases(directory):
    """{class#test: (outcome, text)} of all JUnit XML below a directory. A test reported twice keeps its worst outcome."""
    found, order = {}, ("passed", "skipped", "failed")
    for file in sorted(pathlib.Path(directory).rglob("TEST-*.xml")):
        for case in ET.parse(file).getroot().iter("testcase"):
            name = f"{case.get('classname')}#{case.get('name')}"
            wrong = [*case.findall("failure"), *case.findall("error")]
            text = "\n".join((p.text or p.get("message") or "").strip() for p in wrong)
            result = ("failed" if wrong else "skipped" if case.find("skipped") is not None else "passed", text)
            if name not in found or order.index(result[0]) > order.index(found[name][0]):
                found[name] = result
    return found


def show(ran):
    count = collections.Counter(outcome for outcome, _ in ran.values())
    print(f"{len(ran)} tests in {len({n.split('#')[0] for n in ran})} classes: {count['passed']} passed, "
          f"{count['failed']} failed, {count['skipped']} skipped")
    for name, (outcome, text) in ran.items():
        if outcome == "failed":
            print(f"\nFAILED {name}\n" + "\n".join("  " + line for line in text.splitlines()[:8]))
    if not ran:
        bad("no test ran")


def same(what, wanted, got):
    for name in sorted(set(wanted) - set(got)):
        bad(f"{what}: missing {name}")
    for name in sorted(set(got) - set(wanted)):
        bad(f"{what}: not listed {name}")


def all_passed(ran, skipped):
    for name, (outcome, _) in ran.items():
        if outcome == "failed":
            bad(f"failed {name}")
        elif outcome == "skipped" and name not in skipped:
            bad(f"skipped, and not in the item's list of skipped tests: {name}")


def plan(directory):
    it, root = item(directory), pathlib.Path(directory)
    for key in ("base", "head"):
        if not re.fullmatch(r"[0-9a-f]{40}", it[key]):
            bad(f"{key} is not a full commit SHA")
    if it["base"] == it["head"]:
        bad("base and head are the same commit")
    for path in it["files"]:
        if not re.fullmatch(r"apps/android/[\w./-]+", path) or ".." in path:
            bad(f"not a file of apps/android: {path}")
    if it["patch"] and not (FILE.fullmatch(it["patch"]) and (root / it["patch"]).is_file()):
        bad(f"no such patch: {it['patch']}")
    proofs = it["unit"]["fail"] + it["unit"]["pass"] + it["device"]["fail"] + it["device"]["pass"]
    for name in proofs + it["skipped"]:
        if not TEST.fullmatch(name):
            bad(f"not Class#test: {name}")
    for name, count in collections.Counter(proofs).items():
        if count > 1:
            bad(f"listed twice: {name}")
    for name in it["related"]:
        if not CLASS.fullmatch(name):
            bad(f"not a class name: {name}")
    if proofs and not it["unit"]["fail"] + it["device"]["fail"]:
        bad("a proof needs at least one test that fails on the base")
    if proofs and not it["files"]:
        bad("prove.files does not say which test files to add to the base")
    if type(it["shards"]) is not int or not 1 <= it["shards"] <= 6:
        bad("shards has to be 1 to 6")
    e2e = it["e2e"]
    if e2e:
        for key in ("stack", "flow", "phases", "pictures"):
            if not e2e.get(key):
                bad(f"e2e.{key} is empty: leave e2e out instead, and it is reported as not run")
        for name in [e2e.get("stack", ""), e2e.get("flow", ""), *e2e.get("copy", {})]:
            if not (FILE.fullmatch(name) and (root / "e2e" / name).is_file()):
                bad(f"no such file in e2e/: {name}")
        for path in e2e.get("copy", {}).values():
            if not re.fullmatch(r"(apps/android/app/src|scripts/e2e)[\w./-]*", path) or ".." in path:
                bad(f"e2e.copy goes outside the tests: {path}")
        for key in ("phases", "pictures") if "base" in e2e else ():
            if not e2e["base"].get(key):
                bad(f"e2e.base.{key} is empty: leave e2e.base out to run on the head only")
        for side, run in sides(e2e).items():
            for name in [*run.get("phases", []), *run.get("asks", {}), *run.get("pictures", [])]:
                if not FILE.fullmatch(name):
                    bad(f"not a plain name: {name}")
            if any(type(s) is not int or not 1 <= s <= 900 for s in run.get("asks", {}).values()):
                bad(f"asks of the {side} takes seconds, 1 to 900")
            for phase, facts in expected(e2e, side).items():
                if phase not in run.get("phases", []):
                    bad(f"expect of the {side} names no phase of it: {phase}")
                if type(facts) is not list or not facts or any(type(f) is not str or not f or f != " ".join(f.split()) for f in facts):
                    bad(f"expect of the {side} takes a list of single lines: {phase}")
        # Otherwise a base that already behaves as the head would pass as reproduced.
        for one, other in (("base", "head"), ("head", "base")) if "base" in e2e else ():
            if not any(set(facts) - set(expected(e2e, other).get(phase, facts)) for phase, facts in expected(e2e, one).items()):
                bad(f"no phase that both sides run expects something of the {one} that it does not expect of the {other}")
    if problems:
        return
    print(f"base={it['base']}\nhead={it['head']}")
    print(f"proof={str(bool(proofs)).lower()}\nproof_device={str(any(it['device'].values())).lower()}\nproof_unit={str(any(it['unit'].values())).lower()}")
    print(f"related={str(bool(it['related'])).lower()}\nshards={it['shards']}\nmatrix={json.dumps(list(range(it['shards'])))}")
    print(f"e2e={str(bool(e2e)).lower()}\nsides={json.dumps(list(sides(e2e)))}")


def listing(directory, kind):
    it = item(directory)
    if kind == "related":
        print(",".join(it["related"]))
    elif kind == "device":
        print(",".join(it["device"]["fail"] + it["device"]["pass"]))
    else:
        print(" ".join(f"--tests {t.replace('#', '.')}" for t in it["unit"]["fail"] + it["unit"]["pass"]))


def proof(directory, kind, results):
    listed, ran = item(directory)[kind], cases(results)
    show(ran)
    same("on the base", listed["fail"] + listed["pass"], ran)
    for name in listed["fail"]:
        outcome, text = ran.get(name, ("missing", ""))
        if outcome in ("passed", "skipped"):
            bad(f"should fail on the base, but {outcome}: {name}")
        elif outcome == "failed" and not text.startswith(ASSERTIONS):
            bad(f"failed on the base, but not on an assertion: {name}")
    for name in listed["pass"]:
        if ran.get(name, ("passed",))[0] != "passed":
            bad(f"should pass on the base, but {ran[name][0]}: {name}")


def unit(directory, results, *sources):
    it, ran = item(directory), cases(results)
    show(ran)
    written = sum(len(re.findall(r"@Test\b", f.read_text())) for d in sources for f in pathlib.Path(d).rglob("*.kt"))
    print(f"{written} @Test in the sources")
    if len(ran) != written:
        bad(f"{written} unit tests are written, {len(ran)} ran")
    all_passed(ran, it["skipped"])
    for name in it["unit"]["fail"] + it["unit"]["pass"]:
        if ran.get(name, ("missing",))[0] != "passed":
            bad(f"new unit test did not pass on the head: {name}")


def listed_by_app(file):
    """The tests of `am instrument -r -e log true`, which lists them without running them."""
    found, current = [], None
    for line in pathlib.Path(file).read_text(errors="replace").splitlines():
        match = re.match(r"INSTRUMENTATION_STATUS: (class|test)=(.*)", line.strip())
        if match and match[1] == "class":
            current = match[2]
        elif match and current:
            found.append(f"{current}#{match[2]}")
    return set(found)


def device(directory, listing_file, results):
    it, wanted, ran = item(directory), listed_by_app(listing_file), cases(results)
    show(ran)
    print(f"{len(wanted)} tests listed by the app for this part")
    if not wanted:
        bad("the app listed no test")
    same("related tests", wanted, ran)
    all_passed(ran, it["skipped"])


def total(directory, parts):
    """<parts>/related-<shard>-<attempt>/{all.txt,listing.txt,TEST-*.xml}; a manual re-run adds a higher attempt."""
    it, attempts = item(directory), collections.defaultdict(dict)
    for part in pathlib.Path(parts).glob("related-*-*"):
        _, shard, attempt = part.name.split("-")
        attempts[int(shard)][int(attempt)] = part
    if sorted(attempts) != list(range(it["shards"])):
        bad(f"results of shards {sorted(attempts)}, not of all {it['shards']}")
    ran, wholes = {}, []
    for shard, tries in sorted(attempts.items()):
        part = tries[max(tries)]
        if len(tries) > 1:
            print(f"NOTE shard {shard} was re-run by hand; attempt {max(tries)} counts")
        mine = cases(part)
        for name in set(mine) & set(ran):
            bad(f"ran in two shards: {name}")
        ran |= mine
        wholes.append(listed_by_app(part / "all.txt") if (part / "all.txt").is_file() else set())
    show(ran)
    if any(w != wholes[0] for w in wholes):
        bad("the shards were given different lists")
    same("related tests", wholes[0] if wholes else [], ran)
    all_passed(ran, it["skipped"])
    for name in it["related"]:
        if not any(n.startswith(name + "#") for n in ran):
            bad(f"no test ran of {name}")
    for name in it["device"]["fail"] + it["device"]["pass"]:
        if ran.get(name, ("missing",))[0] != "passed":
            bad(f"new device test did not pass on the head: {name}")


def lint(base, head):
    def issues(file):
        found = collections.Counter()
        for run in json.loads(pathlib.Path(file).read_text())["runs"]:
            for r in run["results"]:
                where = r["locations"][0]["physicalLocation"]["artifactLocation"]["uri"] if r.get("locations") else ""
                # Without the line, which every change above it moves.
                found[(r["ruleId"], where, r["message"]["text"])] += 1
        return found
    old, new = issues(base), issues(head)
    print(f"lint issues: base {sum(old.values())}, head {sum(new.values())}")
    for (rule, where, text), count in sorted((new - old).items()):
        bad(f"new lint issue ({count}): {rule} {where} {text[:200]}")
    for (rule, where, _), count in sorted((old - new).items()):
        print(f"gone ({count}): {rule} {where}")


def scenario(directory):
    e2e = item(directory)["e2e"]
    for name, to in {e2e["stack"]: "scripts/e2e", **e2e.get("copy", {})}.items():
        shutil.copy(pathlib.Path(directory) / "e2e" / name, to)
    print(f"STACK_FILE={e2e['stack']}\nFLOW_FILE={e2e['flow']}")


def asks(directory, side):
    for name, seconds in sides(item(directory)["e2e"])[side].get("asks", {}).items():
        print(name, seconds)


def owned(text):
    return re.search(r"(?<![\w.])ai\.nuphos\.android(?!\w)", text) is not None


def stops(file):
    """Every ANR and crash in the whole device log. Ours fail; those of other apps, such as the launcher, are only listed."""
    lines = file.read_text(errors="replace").splitlines() if file.is_file() else []
    marks = [i for i, line in enumerate(lines) if re.search(r"\blane-log *: flow (begins|ends)$", line)]
    found = [lines[i].split()[-1] for i in marks]
    if found != ["begins", "ends"]:
        bad(f"the device log does not cover the whole flow, so it cannot show that the app kept running; its marks are {found}")
    count = 0
    for i, line in enumerate(lines):
        kind = re.search(r"ANR in |FATAL EXCEPTION|>>> \S+ <<<", line)
        if not kind:
            continue
        # What the same thread logs next under the same tag: the process of an exception and the reason of an ANR are there.
        head = re.match(r"\S+ \S+( +\d+ +\d+) \w (.*?): ", line)
        entry = [line]
        for later in lines[i + 1:i + 200] if head else ():
            same = re.match(r"\S+ \S+( +\d+ +\d+) \w (.*?): ", later)
            if same and same.groups() == head.groups():
                entry.append(later)
            if len(entry) == 4:
                break
        who = line[kind.start():].split("Reason:")[0]
        if kind[0] == "FATAL EXCEPTION":
            who += next((part for part in entry[1:2] if "Process: " in part), "")
        count += 1
        if owned(who):
            bad("our own app crashed or stopped responding")
        else:
            print("of another app, only listed:")
        print("\n".join("  " + part[:300] for part in entry))
    print(f"{len(lines)} lines of device log, {count} ANRs and crashes")


def e2e(directory, side, output, device_log):
    whole, out = item(directory)["e2e"], pathlib.Path(output)
    it, other = sides(whole)[side], "head" if side == "base" else "base"
    file = out / "phases.tsv"
    phases = [line.split("\t") for line in file.read_text().splitlines()] if file.is_file() else []
    if [p[0] for p in phases] != it["phases"]:
        bad(f"phases: wanted {it['phases']}, ran {[p[0] for p in phases]}")
    for name, outcome, *_ in phases:
        print(name, outcome)
        if outcome != "PASS":
            bad(f"phase failed: {name}")
    for phase, facts in expected(whole, side).items():
        file = out / f"{phase}-notes.txt"
        noted = file.read_text(errors="replace") if file.is_file() else ""
        for fact in facts:
            print(f"{phase}: expects {fact}")
            if not shows(noted, fact):
                bad(f"the {side} has to show this in {phase}, and does not: {fact}")
        for fact in set(expected(whole, other).get(phase, [])) - set(facts):
            if shows(noted, fact):
                bad(f"the {side} shows in {phase} what only the {other} should: {fact}")
    for name in it.get("asks", {}):
        answer = out / f"{name}.json"
        if not answer.is_file() or json.loads(answer.read_text()).get("asMeant") is not True:
            bad(f"the stack did not answer as meant: {name}")
    for name in it["pictures"]:
        data = (out / name).read_bytes() if (out / name).is_file() else b""
        if data[:8] != b"\x89PNG\r\n\x1a\n":
            bad(f"no picture {name}")
        else:
            print(name, "x".join(map(str, struct.unpack(">II", data[16:24]))))
    stops(pathlib.Path(device_log))


def shows(noted, fact):
    return re.search(rf"(?<!\S){re.escape(fact)}(?!\S)", noted) is not None


def verdict(directory):
    it, needs = item(directory), json.loads(os.environ["RESULTS"])
    proofs = [*it["unit"].values(), *it["device"].values()]
    rows = [("New tests fail on the base", "proof", any(proofs)), ("Unit tests, lint and builds", "unit", True),
            ("No new lint issue", "lint", True), ("Related device tests", "total", bool(it["related"])),
            ("Real app against a real backend" + (": old behaviour on the base, new on the head" if "base" in (it["e2e"] or {}) else ""),
             "e2e", bool(it["e2e"]))]
    lines = ["| Check | Result |", "| --- | --- |"]
    for title, job, given in rows:
        result = needs[job]["result"]
        word = "NOT RUN (the item has none)" if not given else {"success": "passed", "failure": "FAILED"}.get(result, f"NOT RUN ({result})")
        lines.append(f"| {title} | {word} |")
        if word != "passed":
            bad(f"{title}: {word}")
    attempt = int(os.environ.get("GITHUB_RUN_ATTEMPT", "1"))
    if attempt > 1:
        lines.append(f"\nAttempt {attempt}: jobs were re-run by hand. See the earlier attempts for what failed first.")
    text = f"## {pathlib.Path(directory).name}: {'NOT PASSED' if problems else 'passed'}\n\nbase `{it['base']}`, head `{it['head']}`\n\n" + "\n".join(lines) + "\n"
    print(text)
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as file:
            file.write(text)


command, *arguments = sys.argv[1:]
{"plan": plan, "list": listing, "proof": proof, "unit": unit, "device": device, "total": total, "lint": lint, "scenario": scenario, "asks": asks, "e2e": e2e, "verdict": verdict}[command](*arguments)
if command not in ("plan", "list", "scenario", "asks"):
    print("RESULT:", "NOT as expected" if problems else "as expected")
sys.exit(bool(problems))
