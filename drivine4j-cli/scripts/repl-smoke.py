#!/usr/bin/env python3
"""Drives the drivine binary's REPL on a pseudo-terminal, as a person would, and checks what it shows.

    python3 drivine4j-cli/scripts/repl-smoke.py path/to/drivine

The native image's terminal is JLine's exec provider, which runs stty: this checks it reads keys, shows the prompt, runs
a statement over two lines, drops one at Ctrl-C and leaves at :exit with 0, so a gap in the image's metadata shows here.
cli-native.yml runs it.
"""
import fcntl
import os
import pty
import struct
import termios
import select
import sys
import time


def main(binary):
    pid, fd = pty.fork()
    if pid == 0:
        os.execv(binary, [binary, "-a", "sqlite::memory:", "--format", "plain", "--history", "in-memory"])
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
    for keys in [b"RETURN 1 AS n;\r", b"RETURN\r", b"2 AS m;\r", b"RETURN 3 AS k\r", b"\x03", b":exit\r"]:
        os.write(fd, keys)
        drain(2)
    drain(3)
    _, status = os.waitpid(pid, 0)
    code = os.waitstatus_to_exitcode(status)
    text = shown.decode("utf-8", "replace")
    print(text)
    print(f"exit {code}")
    wanted = ["Connected to SQLite", "drivine@sqlite> ", "  > ", "n\r\n1", "m\r\n2", "Interrupted", "Bye!"]
    missing = [w for w in wanted if w not in text]
    if code != 0 or missing or "k\r\n3" in text:
        print(f"::error::The REPL on a terminal didn't show {missing}, ran the statement Ctrl-C dropped, or exited with {code}")
        sys.exit(1)


if __name__ == "__main__":
    main(sys.argv[1])
