#!/usr/bin/env python3
"""Writes the instrumented tests as groups for test_all.sh, one per line: class#test,class#test,..."""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent / "app/src/androidTest/java"
SLOW = re.compile("CameraScreen|LabScreens|EndToEnd|Npu|CameraEngine|Aperture|Depth")
wanted = sys.argv[1] if len(sys.argv) > 1 else ""
found = 0
for file in sorted(ROOT.rglob("*.kt")):
    text = file.read_text()
    name = ".".join(file.relative_to(ROOT).with_suffix("").parts)
    tests = re.findall(r"^\s*@Test\b[^\n]*\n(?:\s*@[^\n]*\n)*\s*fun (\w+)", text, re.M)
    if len(tests) != len(re.findall(r"^\s*@Test\b", text, re.M)):
        sys.exit(f"{name}: a test without a name I can read")
    if not re.search(wanted, name):
        continue
    found += len(tests)
    size = 4 if SLOW.search(name) else 12
    for i in range(0, len(tests), size):
        print(",".join(f"{name}#{t}" for t in tests[i:i + size]))
if not found:
    sys.exit(f"no tests match '{wanted}'")
