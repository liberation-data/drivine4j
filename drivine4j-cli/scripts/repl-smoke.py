#!/usr/bin/env python3
"""Drives the drivine binary's REPL on a pseudo-terminal, as a person would, and checks what it shows.

    python3 drivine4j-cli/scripts/repl-smoke.py path/to/drivine

The native image's terminal is JLine's exec provider, which runs stty: this checks it reads keys, shows the prompt, runs
a statement over two lines, drops one at Ctrl-C and leaves at :exit with 0, and runs with stdout a file, the password asked on the terminal, so a gap in the image's metadata shows here.
cli-native.yml runs it.
"""
import fcntl
import os
import pty
import struct
import termios
import select
import sys
import tempfile
import time


def typed(binary, keys, stdout=None, address="sqlite::memory:"):
    """The REPL on [address] given each of [keys] in turn, a pause after each: what it showed and its exit code.
    [stdout], where given, is a file the REPL's stdout goes to, not the terminal."""
    pid, fd = pty.fork()
    if pid == 0:
        if stdout:
            os.dup2(os.open(stdout, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), 1)
        # The scratch in the temporary folder this script looks in: the JVM's start script reads JAVA_OPTS, the binary
        # /tmp, which is this script's too where TMPDIR isn't set, as on CI.
        os.environ["JAVA_OPTS"] = "-Djava.io.tmpdir=" + tempfile.gettempdir()
        for name in [name for name in os.environ if name.startswith("DRIVINE_")]:
            del os.environ[name]
        os.execv(binary, [binary, "-a", address, "--format", "plain", "--history", "in-memory"])
    # 24 rows of 80 columns: a terminal of no width, as a new one is, shows the prompt squeezed to nothing.
    fcntl.ioctl(fd, termios.TIOCSWINSZ, struct.pack("HHHH", 24, 80, 0, 0))
    shown = b""

    def drain(seconds):
        nonlocal shown
        end = time.time() + seconds
        while time.time() < end:
            ready, _, _ = select.select([fd], [], [], 0.1)
            if ready:
                try:
                    data = os.read(fd, 4096)
                except OSError:
                    return
                if not data:
                    return
                shown += data

    drain(5)
    for key in keys:
        try:
            os.write(fd, key)
        except OSError:
            # The run has ended, as at exit 3 once the password is given: the terminal takes no more keys.
            break
        drain(2)
    drain(3)
    _, status = os.waitpid(pid, 0)
    code = os.waitstatus_to_exitcode(status)
    text = shown.decode("utf-8", "replace")
    print(text)
    print(f"exit {code}")
    return text, code


def scratches():
    return {name for name in os.listdir(tempfile.gettempdir()) if name.startswith("drivine-")}


def main(binary):
    text, code = typed(binary, [b"RETURN 1 AS n;\r", b"RETURN\r", b"2 AS m;\r", b"RETURN 3 AS k\r", b"\x03", b":exit\r"])
    wanted = ["Connected to SQLite", "drivine@sqlite> ", "  > ", "n\r\n1", "m\r\n2", "Interrupted", "Bye!"]
    missing = [w for w in wanted if w not in text]
    if code != 0 or missing or "k\r\n3" in text:
        print(f"::error::The REPL on a terminal didn't show {missing}, ran the statement Ctrl-C dropped, or exited with {code}")
        sys.exit(1)
    before = scratches()
    text, code = typed(binary, [b"UNWIND range(1, 1000000000) AS x RETURN count(x) AS c;\r", b"\x03"])
    left = scratches() - before
    if code != 130 or left:
        print(f"::error::Ctrl-C while a statement ran exited with {code}, not 130, or left sqlite::memory:'s scratch {left}")
        sys.exit(1)
    # stdin a terminal and stdout a file is the REPL's too, its prompts on stderr and its results in the file.
    with tempfile.TemporaryDirectory() as folder:
        results = os.path.join(folder, "out.txt")
        text, code = typed(binary, [b"RETURN 1 AS n;\r", b":exit\r"], stdout=results)
        with open(results) as f:
            written = f.read()
    if code != 0 or "drivine@sqlite> " not in text or "Bye!" not in text or written != "n\n1\n":
        print(f"::error::With stdout a file, the REPL didn't prompt on the terminal, wrote {written!r}, or exited with {code}")
        sys.exit(1)
    # With stdout a file, the password is asked on the terminal too, with no echo: a store that isn't there then exits 3.
    with tempfile.TemporaryDirectory() as folder:
        text, code = typed(binary, [b"sekrit\r", b"RETURN 1;\r"], stdout=os.path.join(folder, "out.txt"),
                           address="neo4j://127.0.0.1:1")
    if code != 3 or "Password: " not in text or "sekrit" in text:
        print(f"::error::With stdout a file, the password wasn't asked on the terminal, was echoed, or the run exited with {code}")
        sys.exit(1)


if __name__ == "__main__":
    main(sys.argv[1])
