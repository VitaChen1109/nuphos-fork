"""Prints what a test run's JUnit XML says and checks it.

results.py green <minimum tests> <dir>...   every test passed
results.py red <tests> <failures> <dir>...  exactly that many ran and failed, each on an assertion
results.py total <tests> <dir>...           exactly that many are reported, and none failed
"""
import pathlib
import sys
import xml.etree.ElementTree as ET

mode, *rest = sys.argv[1:]
numbers = 2 if mode == "red" else 1
wanted, dirs = [int(n) for n in rest[:numbers]], rest[numbers:]
cases = []
for directory in dirs:
    for file in pathlib.Path(directory).rglob("TEST-*.xml"):
        cases += ET.parse(file).getroot().iter("testcase")
failed = [(c, p) for c in cases for p in (*c.findall("failure"), *c.findall("error"))]
skipped = [c for c in cases if c.find("skipped") is not None]
classes = {c.get("classname") for c in cases}
seconds = sum(float(c.get("time") or 0) for c in cases)
print(f"{len(cases)} tests in {len(classes)} classes: {len(cases) - len(failed) - len(skipped)} passed, "
      f"{len(failed)} failed, {len(skipped)} skipped, {seconds:.0f} s of test time")
for case, problem in failed:
    print(f"\nFAILED {case.get('classname')}.{case.get('name')}")
    print("\n".join("  " + line for line in (problem.text or problem.get("message") or "").splitlines()[:8]))
if mode == "green":
    ok = not failed and len(cases) - len(skipped) >= wanted[0]
elif mode == "total":
    ok = not failed and len(cases) == wanted[0]
else:
    assertion = ("java.lang.AssertionError", "junit.framework.AssertionFailedError", "org.junit.ComparisonFailure")
    real = [p for _, p in failed if (p.text or p.get("message") or "").strip().startswith(assertion)]
    ok = [len(cases), len(failed)] == wanted and len(real) == len(failed)
    print("\nEvery failure is an assertion:", len(real) == len(failed))
print("RESULT:", "as expected" if ok else "NOT as expected")
sys.exit(not ok)
