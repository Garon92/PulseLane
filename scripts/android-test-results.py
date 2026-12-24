#!/usr/bin/env python3
"""One `am instrument -r` log of scripts/android-tests.sh: its tests go to the results table and the run's summary, and
the failed ones are printed as Class#method for the retry.

A run that did not finish is a failure of its whole class (review of 24. 11. 2026): a crashed process, a log without the
instrumentation's own end, fewer tests than it announced or no test at all used to count as "0 failed", because only
finished tests were looked at. The test that was running when the process went down counts as an error.

Usage: android-test-results.py LOG TABLE WHEN COMMIT VERSION SUITE ATTEMPT SECONDS LOAD SUMMARY CLASS
       android-test-results.py --self-test
"""
import sys

NAMES = {"0": "pass", "-1": "error", "-2": "fail", "-3": "skipped", "-4": "skipped"}
PACKAGE = "cz.garon.pulselane."


def read(lines):
    """Returns (rows, problem): rows of (class, test, result), and why this is not a finished run (None when it is)."""
    rows, block, crashed, announced, running, finished = [], {}, None, None, None, False
    for line in lines:
        line = line.rstrip("\n")
        if line.startswith("INSTRUMENTATION_STATUS: "):
            key, _, value = line[len("INSTRUMENTATION_STATUS: "):].partition("=")
            if key in ("class", "test"):
                block[key] = value
            elif key == "numtests" and value.strip().isdigit():
                announced = int(value)
        elif line.startswith("INSTRUMENTATION_STATUS_CODE: "):
            code = line.split(": ", 1)[1].strip()
            if "test" in block:
                test = (block.get("class", "").rsplit(".", 1)[-1], block["test"])
                if code == "1":
                    running = test
                else:
                    rows.append(test + (NAMES.get(code, "error"),))
                    running = None
            block = {}
        elif line.startswith("INSTRUMENTATION_RESULT: shortMsg="):
            crashed = line.split("=", 1)[1]
        elif line.startswith("INSTRUMENTATION_CODE: "):
            finished = line.split(": ", 1)[1].strip() == "-1"
    if running is not None:
        rows.append(running + ("error",))
    if crashed:
        problem = f"the run stopped: {crashed}"
    elif not finished:
        problem = "the run did not finish"
    elif not rows:
        problem = "no test ran"
    elif announced is not None and len(rows) < announced:
        problem = f"only {len(rows)} of {announced} tests ran"
    else:
        problem = None
    return rows, problem


def failures(rows, problem, name):
    """What the retry runs again: the failed tests, or the whole class when the run itself is no finished run."""
    if problem:
        return [PACKAGE + name]
    return [f"{PACKAGE}{cls}#{test}" for cls, test, result in rows if result in ("fail", "error")]


def main(argv):
    log, table, when, commit, version, suite, attempt, seconds, load, summary, name = argv
    try:
        with open(log, encoding="utf-8", errors="replace") as source:
            rows, problem = read(source)
    except OSError as error:
        rows, problem = [], f"no log: {error.strerror}"
    with open(table, "a", encoding="utf-8") as out:
        for cls, test, result in rows:
            out.write("\t".join([when, commit, version, suite, attempt, cls, test, result, seconds, load]) + "\n")
        if problem:
            out.write("\t".join([when, commit, version, suite, attempt, name, "(run)", "error", seconds, load]) + "\n")
    counts = {r: sum(1 for *_, x in rows if x == r) for r in ("pass", "fail", "error", "skipped")}
    text = (f"{suite} {name} (attempt {attempt}): {counts['pass']} passed, {counts['fail'] + counts['error']} failed, "
            f"{counts['skipped']} skipped in {seconds} s at load {load}" + (f"; NOT A FINISHED RUN, {problem}" if problem else ""))
    with open(summary, "a", encoding="utf-8") as out:
        out.write(text + "\n")
        for cls, test, result in rows:
            if result in ("fail", "error"):
                out.write(f"  {result}: {cls}#{test}\n")
        if problem:
            out.write(f"  error: {name} ({problem})\n")
    print(text, file=sys.stderr)
    for spec in failures(rows, problem, name):
        print(spec)


def self_test():
    def status(cls, test, code, total=2):
        return [f"INSTRUMENTATION_STATUS: class={PACKAGE}{cls}", f"INSTRUMENTATION_STATUS: numtests={total}",
                f"INSTRUMENTATION_STATUS: test={test}", f"INSTRUMENTATION_STATUS_CODE: {code}"]

    def ran(cls, test, code, total=2):
        return status(cls, test, 1, total) + status(cls, test, code, total)

    end = ["INSTRUMENTATION_RESULT: stream=", "OK (2 tests)", "INSTRUMENTATION_CODE: -1"]
    cases = [
        ("two passes", ran("A", "x", 0) + ran("A", "y", 0) + end,
         [("A", "x", "pass"), ("A", "y", "pass")], None, []),
        ("a failure and an assumption", ran("A", "x", -2) + ran("A", "y", -4) + end,
         [("A", "x", "fail"), ("A", "y", "skipped")], None, [PACKAGE + "A#x"]),
        ("an error", ran("A", "x", -1) + ran("A", "y", 0) + end,
         [("A", "x", "error"), ("A", "y", "pass")], None, [PACKAGE + "A#x"]),
        ("the process crashed in the second test",
         ran("A", "x", 0) + status("A", "y", 1) + ["INSTRUMENTATION_RESULT: shortMsg=Process crashed.", "INSTRUMENTATION_CODE: 0"],
         [("A", "x", "pass"), ("A", "y", "error")], "the run stopped: Process crashed.", [PACKAGE + "A"]),
        ("the process crashed before any test", ["INSTRUMENTATION_RESULT: shortMsg=Process crashed.", "INSTRUMENTATION_CODE: 0"],
         [], "the run stopped: Process crashed.", [PACKAGE + "A"]),
        ("an empty log", [], [], "the run did not finish", [PACKAGE + "A"]),
        ("a log cut off after a finished test", ran("A", "x", 0), [("A", "x", "pass")], "the run did not finish", [PACKAGE + "A"]),
        ("the instrumentation did not start", ["INSTRUMENTATION_STATUS: Error=Unable to find instrumentation info",
                                               "INSTRUMENTATION_STATUS_CODE: -1", "INSTRUMENTATION_FAILED: x/y"],
         [], "the run did not finish", [PACKAGE + "A"]),
        ("a finished run without a test", ["INSTRUMENTATION_RESULT: stream=", "OK (0 tests)", "INSTRUMENTATION_CODE: -1"],
         [], "no test ran", [PACKAGE + "A"]),
        ("fewer tests than announced", ran("A", "x", 0, 3) + ran("A", "y", 0, 3) + end,
         [("A", "x", "pass"), ("A", "y", "pass")], "only 2 of 3 tests ran", [PACKAGE + "A"]),
    ]
    bad = 0
    for label, lines, rows, problem, failed in cases:
        got_rows, got_problem = read(lines)
        got = (got_rows, got_problem, failures(got_rows, got_problem, "A"))
        if got != (rows, problem, failed):
            bad += 1
            print(f"self-test failed: {label}: {got}", file=sys.stderr)
    if bad:
        sys.exit(1)
    print(f"android-test-results: {len(cases)} cases read as expected")


if __name__ == "__main__":
    if sys.argv[1:] == ["--self-test"]:
        self_test()
    elif len(sys.argv) == 12:
        main(sys.argv[1:])
    else:
        sys.exit(__doc__)
