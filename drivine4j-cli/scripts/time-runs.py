#!/usr/bin/env python3
"""Times the drivine binary's runs, for #706's startup target, and prints each time to the log and the step's summary.

    python3 drivine4j-cli/scripts/time-runs.py path/to/drivine "native, linux x64"

It times `--version`; one statement on `sqlite::memory:` cold, where SQLite's library isn't in the cache yet, and then
warm, where it is (the CLI writes it there on its first run, see README.md); and a Bolt address whose connection is
refused, which needs no store. The runs share a home of their own, empty at the start, so the first SQLite run is cold
whatever the runner's home holds, and the later ones find the library it cached. A warm or repeated run's time is the median of five. cli-native.yml and
cli-macos-signed.yml run it.
"""
import os
import shutil
import statistics
import subprocess
import sys
import tempfile
import time

RUNS = 5


def timed(binary, args, env):
    """The wall time of one run of [binary] with [args], in milliseconds, and its exit code."""
    started = time.perf_counter()
    done = subprocess.run([binary] + args, env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    return (time.perf_counter() - started) * 1000, done.returncode


def main():
    binary, label = sys.argv[1], sys.argv[2]
    home = tempfile.mkdtemp(prefix="drivine-time-home-")
    env = {k: v for k, v in os.environ.items() if k not in ("XDG_CACHE_HOME", "LOCALAPPDATA")}
    env["HOME"] = home
    sqlite = ["-a", "sqlite::memory:", "RETURN 1 AS n"]
    lines = []

    def median_of(title, args):
        times = [timed(binary, args, env) for _ in range(RUNS)]
        codes = sorted({code for _, code in times})
        runs = ", ".join(f"{t:.0f}" for t, _ in times)
        lines.append(f"- {title}: {statistics.median(t for t, _ in times):.0f} ms, median of {RUNS} ({runs}), exit {codes}")

    median_of("`drivine --version`", ["--version"])
    cold, code = timed(binary, sqlite, env)
    lines.append(f"- `drivine -a sqlite::memory: 'RETURN 1 AS n'`, cold (SQLite's library written to the cache): {cold:.0f} ms, exit {code}")
    median_of("`drivine -a sqlite::memory: 'RETURN 1 AS n'`, warm (SQLite's library cached)", sqlite)
    median_of("`drivine -a bolt://127.0.0.1:1 'RETURN 1'` (the connection refused)", ["-a", "bolt://127.0.0.1:1", "RETURN 1"])
    shutil.rmtree(home, ignore_errors=True)

    report = [f"### drivine startup, {label}", ""] + lines
    print("\n".join(report))
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a") as out:
            out.write("\n".join(report) + "\n\n")


if __name__ == "__main__":
    main()
