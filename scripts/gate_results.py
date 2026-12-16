#!/usr/bin/env python3
"""scripts/gate's reader: what a gate's steps found, as a short verdict and a receipt.

    gate_results.py failed-classes <JVM results folder>
    gate_results.py verdict <run folder> <turn exit status> <seconds in all> <receipts folder>
    gate_results.py counts <JVM results folder>

Run by scripts/gate; nothing else needs it. The verdict goes to standard output (about ten
lines) and its exit status is the gate's: 0 passed, 1 failed, 2 refused, 3 no verdict, 75 no
build turn. The receipt is written only for a gate that ran to its end.
"""
import glob
import os
import re
import sys
import time
import xml.etree.ElementTree as ET

BUDGET_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "gate.time-budget")


def read_results(folder):
    """Every test case in a folder of JUnit XML: (class, name, outcome, message)."""
    cases = []
    for path in sorted(glob.glob(os.path.join(folder, "*.xml"))):
        try:
            root = ET.parse(path).getroot()
        except ET.ParseError:
            cases.append(("?", os.path.basename(path), "unreadable", "the result file is not XML"))
            continue
        suites = [root] if root.tag == "testsuite" else root.findall("testsuite")
        for suite in suites:
            for case in suite.findall("testcase"):
                cls = case.get("classname") or suite.get("name") or "?"
                outcome, message = "passed", ""
                for kind in ("failure", "error"):
                    found = case.find(kind)
                    if found is not None:
                        outcome = "failed"
                        message = (found.get("message") or found.get("type") or "").strip().splitlines()
                        message = message[0][:200] if message else (found.get("type") or "")
                        break
                else:
                    if case.find("skipped") is not None:
                        outcome = "skipped"
                cases.append((cls, case.get("name") or "?", outcome, message))
    return cases


def counts(cases):
    failed = sum(1 for c in cases if c[2] in ("failed", "unreadable"))
    skipped = sum(1 for c in cases if c[2] == "skipped")
    return len(cases), failed, skipped


def failed_classes(cases):
    seen = []
    for cls, _, outcome, _ in cases:
        if outcome in ("failed", "unreadable") and cls not in seen:
            seen.append(cls)
    return seen


def budget_classes():
    try:
        with open(BUDGET_FILE, encoding="utf-8") as f:
            return {l.strip() for l in f if l.strip() and not l.lstrip().startswith("#")}
    except OSError:
        return set()


def short(cls):
    return cls.rsplit(".", 1)[-1]


def minutes(seconds):
    seconds = int(seconds)
    return f"{seconds // 60}m{seconds % 60:02d}s" if seconds >= 60 else f"{seconds}s"


def gib(path):
    try:
        with open(path) as f:
            return f"peak {int(f.read().strip()) / 2**30:.1f} GiB"
    except (OSError, ValueError):
        return ""


def read_lines(path):
    try:
        with open(path, encoding="utf-8", errors="replace") as f:
            return f.read()
    except OSError:
        return ""


def native_counts(log):
    passed = failed = ignored = 0
    for m in re.finditer(r"test result: \w+\. (\d+) passed; (\d+) failed; (\d+) ignored", log):
        passed += int(m.group(1)); failed += int(m.group(2)); ignored += int(m.group(3))
    return passed, failed, ignored


def verdict(run, turn_rc, seconds, receipts):
    turn_rc, seconds = int(turn_rc), int(seconds)
    meta = dict(l.split("=", 1) for l in read_lines(os.path.join(run, "meta")).splitlines() if "=" in l)
    commit = read_lines(os.path.join(run, "commit")).strip()
    mode, positions = meta.get("mode", "?"), meta.get("positions", "?")
    head = f"{mode} gate, switch {positions}, {commit[:12]} ({meta.get('branch', '?')}, slice {meta.get('slice', '?')})"
    refused = read_lines(os.path.join(run, "refused")).strip()
    if refused:
        print(f"GATE REFUSED  {head}\n  {refused.split(chr(9), 1)[-1]}\n  nothing was run; logs {run}")
        return 2
    if turn_rc == 75:
        print(f"GATE NOT RUN  {head}\n  the phone build turn was not had in 40 minutes (build-turn gave up); tell the lead\n  logs {run}")
        return 75
    steps = []
    for line in read_lines(os.path.join(run, "steps.tsv")).splitlines():
        parts = line.split("\t")
        if len(parts) == 3:
            steps.append((parts[0], int(parts[1]), int(parts[2])))
    by_name = {s[0]: s for s in steps}
    pos_list = positions.split("+")
    if mode == "full":
        expected = ["pin-check", "native"] + [f"jvm-{p}" for p in pos_list] + [f"lint-debug-{p}" for p in pos_list]
    else:
        expected = ["pin-check", "named-off", "jvm-on"]
    budget = budget_classes()
    lines, receipt, failures, named = [], [], [], []
    positions_seen = {}
    ok = True
    for name in expected:
        if name not in by_name:
            if "pin-check" in by_name and by_name["pin-check"][1] != 0:
                lines.append(f"  {name:<15} not run (the pin check failed)")
            else:
                lines.append(f"  {name:<15} NOT RUN (the gate stopped early: see gate.log)")
            receipt.append(f"step.{name}=not-run")
            ok = False
            continue
        _, rc, secs = by_name[name]
        log = read_lines(os.path.join(run, f"{name}.log"))
        detail, note, result = "", [], "passed" if rc == 0 else "FAILED"
        if name == "native":
            p, f, i = native_counts(log)
            detail = f"{p} passed, {f} failed, {i} ignored"
            if rc == 0 and p == 0:
                result, note = "FAILED", ["no native test ran"]
        elif name.startswith(("jvm-", "named-")):
            cases = read_results(os.path.join(run, name))
            total, failed, skipped = counts(cases)
            detail = f"{total} tests, {failed} failed, {skipped} skipped"
            if rc != 0:
                fails = [c for c in cases if c[2] in ("failed", "unreadable")]
                classes = failed_classes(cases)
                if not fails or "There were failing tests" not in log or "attempt(s) to reach the network" in log:
                    note.append("the run failed for a reason besides its tests: see the log")
                    failures += [f"{name}: {c[0]}.{c[1]}: {c[3]}" for c in fails]
                    named += [f"{short(c[0])}.{c[1]}" for c in fails]
                else:
                    passed_alone = []
                    for cls in classes:
                        alone = by_name.get(f"{name}.alone.{short(cls)}")
                        if alone is not None:
                            a_total, a_failed, _ = counts(read_results(os.path.join(run, f"{name}.alone.{short(cls)}")))
                            if alone[1] == 0 and a_total > 0 and a_failed == 0:
                                passed_alone.append(cls)
                                n = sum(1 for c in fails if c[0] == cls)
                                note.append(f"{short(cls)} failed in the full run ({n} tests), passed alone ({minutes(alone[2])})")
                                failures += [f"{name} (then passed alone): {c[0]}.{c[1]}: {c[3]}" for c in fails if c[0] == cls]
                                continue
                            note.append(f"{short(cls)} failed again alone")
                    still = [c for c in fails if c[0] not in passed_alone]
                    failures += [f"{name}: {c[0]}.{c[1]}: {c[3]}" for c in still]
                    named += [f"{short(c[0])}.{c[1]}" for c in still]
                    if not still:
                        result = "passed"
            if name == "jvm-off" and mode == "full":
                default = [c for c in cases if c[0].endswith("HostScreensTest") and c[1] == "theSwitchIsOffByDefault"]
                if not default or default[0][2] != "passed":
                    result = "FAILED"
                    note.append("HostScreensTest.theSwitchIsOffByDefault did not run and pass: is the switch off by default?")
                    failures.append(f"{name}: HostScreensTest.theSwitchIsOffByDefault {'missing' if not default else default[0][2]}")
                    named.append("HostScreensTest.theSwitchIsOffByDefault")
            if total == 0 and result == "passed":
                result, note = "FAILED", note + ["no test ran"]
        elif name.startswith("lint-debug-"):
            m = re.search(r"(\d+) errors?, (\d+) warnings?", read_lines(os.path.join(run, f"{name}.txt")))
            if m:
                detail = f"lint {m.group(1)} errors, {m.group(2)} warnings"
        if result != "passed":
            ok = False
            if rc != 0 and not note and name not in ("native",) and not name.startswith(("jvm-", "named-")):
                failures.append(f"{name}: exit {rc}; see {name}.log")
        peak = gib(os.path.join(run, f"{name}.peak"))
        lines.append(f"  {name:<15} {result:<6} {minutes(secs):>6}   {detail:<36} {peak}".rstrip())
        for n in note:
            lines.append(f"  {'':<15} {n}")
        receipt.append(f"step.{name}={result} {secs}s {detail}{' (' + '; '.join(note) + ')' if note else ''}")
        if mode == "full" and name.startswith("jvm-"):
            # One position's own word, for a reader that needs that position alone (the release
            # building one-host ON, say). Only a full gate's receipt (<commit>.off+on.full)
            # carries these; a --switch receipt is named <commit>.on.full and read by nobody.
            positions_seen[name[4:]] = "PASS" if result == "passed" else "FAIL"
    changed = read_lines(os.path.join(run, "changed")).strip()
    if changed:
        ok = False
    word = "PASSED" if ok else ("INVALID" if changed else "FAILED")
    with open(os.path.join(run, "failed.txt"), "w", encoding="utf-8") as f:
        f.write("\n".join(failures) + ("\n" if failures else ""))
    waited = read_lines(os.path.join(run, "waited")).strip() or "?"
    out = [f"GATE {word}  {head}"] + lines
    if changed:
        out.append(f"  VOID: {changed}")
    if named:
        shown = ", ".join(named[:6])
        more = f" and {len(named) - 6} more" if len(named) > 6 else ""
        out.append(f"  failed: {shown}{more} (all in failed.txt)")
    out.append(f"  waited {waited}s for the phone turn; {minutes(seconds)} in all")
    out.append(f"  logs    {run}")
    name = f"{commit}.{positions}.{mode}"
    os.makedirs(receipts, exist_ok=True)
    path = os.path.join(receipts, name)
    body = [f"commit={commit}", f"mode={mode}", f"positions={positions}", f"verdict={word.replace('PASSED', 'PASS').replace('FAILED', 'FAIL')}",
            f"finished={time.strftime('%Y-%m-%dT%H:%M:%S%z')}", f"seconds={seconds}", f"waited={waited}",
            f"classes={meta.get('classes', '')}", f"slice={meta.get('slice', '')}", f"tree={meta.get('tree', '')}",
            f"branch={meta.get('branch', '')}", f"gate={meta.get('gate', '')}", f"run={run}"] + receipt
    # position.<off|on>=PASS only when that position's suite passed AND the gate as a whole was
    # valid (a tree changed during the run voids every word in it).
    body += [f"position.{p}={'FAIL' if changed else w}" for p, w in positions_seen.items()]
    # Descriptive only. Older runs did not pin either setting in meta.
    clocks = meta.get("test_clocks")
    baseline = meta.get("native_baseline")
    body.append("test_clocks=" + (clocks if clocks in ("fast", "original") else "unknown"))
    if mode == "round":
        body.append("native_baseline=not-run")
    else:
        body.append("native_baseline=" + (baseline if baseline in ("0", "1") else "unknown"))
    with open(path + ".new", "w", encoding="utf-8") as f:
        f.write("\n".join(body) + "\n")
    os.replace(path + ".new", path)
    out.append(f"  receipt {path}")
    print("\n".join(out))
    return 0 if ok else 1


def main(argv):
    if len(argv) >= 2 and argv[0] == "failed-classes":
        print("\n".join(failed_classes(read_results(argv[1]))))
        return 0
    if len(argv) >= 2 and argv[0] == "counts":
        total, failed, skipped = counts(read_results(argv[1]))
        print(f"{total} tests, {failed} failed, {skipped} skipped")
        return 0
    if len(argv) == 5 and argv[0] == "verdict":
        return verdict(*argv[1:])
    print(__doc__, file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
