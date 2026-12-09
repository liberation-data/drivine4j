"""
The SQLite extension's check: the shared library loaded by a real SQLite, apsw's, as a loadable extension, and its
functions called through SQL; then drivine_compile and drivine_gc_collect called through ctypes from the same path, in
the same process, so one image serves both. First, in a process of its own, it checks the library stays loaded once the
last connection that loaded it closes, and that connections loading, using and closing it in turn leave the process
running (#351).

    python3 check/extension-native.py <libdrivinecypher.so|.dylib|.dll> <compiler version> [host.json]

With host.json (the spec's host.yaml as `./gradlew hostSpecJson` writes it), each `function` step of host.yaml whose
function the extension registers is called through SQL, as SQLite calls it for a compiled statement, and must give its
`result`, fail with its `error`, or its values ascend; the functions it doesn't register yet are named. HostSpecTest runs the same steps on the
module's code directly, on every target.

In place of the library, `--installed` checks the installed Python package drivine-cypher-compiler's library instead,
as a host finds it. It needs apsw (check/extension-requirements.txt). It prints what it checked, and exits 1 naming
each check that failed.
"""
import ctypes
import json
import math
import subprocess
import sys

import apsw

FLOOR = 64 * 1024 * 1024
failures = []


def check(what, got, expected):
    report(what, got == expected, f"got {got!r}, expected {expected!r}")


def report(what, passed, why):
    if passed:
        print(f"ok: {what}")
    else:
        failures.append(what)
        print(f"::error::{what}: {why}")


def refused(what, connection, sql, message):
    """The statement fails, with SQLite's error holding the message."""
    try:
        connection.execute(sql).fetchall()
        got = "no error"
    except apsw.Error as e:
        got = f"{type(e).__name__}: {e}"
    report(what, message in got, f"got {got!r}, expected an error with {message!r}")


def sql_value(value):
    """A value of the spec's files as a SQL value: {$float: ...} the float it names, and the rest as JSON gives it."""
    if isinstance(value, dict) and set(value) == {"$float"}:
        return float(value["$float"].replace("Infinity", "inf"))
    if isinstance(value, (dict, list, bool)):
        raise ValueError(f"No SQL value of {value!r}")
    return value


def same(got, expected):
    """Equal, and of the same type: a whole number is not a float, and NaN is NaN."""
    if type(got) is not type(expected):
        return False
    if isinstance(got, float) and math.isnan(got):
        return math.isnan(expected)
    return got == expected


def refuse_nan(values):
    """SQLite binds a NaN as NULL, so the function would be given null, not what the step says."""
    if any(isinstance(v, float) and math.isnan(v) for v in values):
        raise ValueError("SQLite can't be given NaN as an argument")


HELD = "drivine4j#421 (layout 2)"
"""The note of a step held until SQLite's timestamps keep nine digits (layout 2): it runs, and must fail, as HostSpecTest's."""


def run_step(connection, name, step):
    """The step through SQL: None where it gives what it says, else why not. Raises ValueError where it can't be run."""
    if "ascending" in step:
        values = [sql_value(v) for v in step["ascending"]]
        if len(values) < 2:
            raise ValueError("ascending has two values or more, each before the next")
        refuse_nan(values)
        for a, b in zip(values, values[1:]):
            try:
                before = connection.execute(f"SELECT {name}(?) < {name}(?)", (a, b)).fetchall()[0][0]
            except Exception as e:  # noqa: BLE001 - SQLite's error, or one a function raised through it
                return f"{name}({a!r}) before {name}({b!r}): failed: {type(e).__name__}: {e}"
            if before != 1:
                return f"{name}({a!r}) before {name}({b!r}): got {before!r}"
        return None
    args = [sql_value(v) for v in step["args"]]
    refuse_nan(args)
    expected = None if "error" in step else sql_value(step["result"])
    try:
        got = connection.execute(f"SELECT {name}({', '.join('?' for _ in args)})", args).fetchall()[0][0]
    except Exception as e:  # noqa: BLE001 - SQLite's error, or one a function raised through it
        if "error" in step and step["error"] in str(e):
            return None
        wanted = f"expected {step['error']!r}" if "error" in step else f"expected {expected!r}"
        return f"{name}{tuple(args)!r}: failed with {type(e).__name__}: {e}, {wanted}"
    if "error" in step:
        return f"{name}{tuple(args)!r}: gave {got!r}, expected it to fail with {step['error']!r}"
    if not same(got, expected):
        return f"{name}{tuple(args)!r}: got {got!r}, expected {expected!r}"
    return None


def host_steps(connection, host):
    """
    Each function step of host.yaml whose function the extension registers, through SQL; the functions it doesn't. A step
    held for layout 2 (HELD in its note) must fail, and is listed; one that passes fails the check, so its hold comes off.
    """
    registered = {row[0] for row in connection.execute("SELECT name FROM pragma_function_list")}
    ran, pending, held = 0, set(), []
    for case in host["cases"]:
        for index, step in enumerate(case["steps"], 1):
            name = step.get("function")
            if name is None:
                continue  # A read, a sort key or a write: no host function.
            if name not in registered:
                pending.add(name)
                continue
            where = f"host.yaml {case['name']}, step {index}"
            try:
                why = run_step(connection, name, step)
            except ValueError as e:
                report(f"{where}: {name}", False, f"can't be run: {e}")
                continue
            if HELD in step.get("note", ""):
                if why is None:
                    report(f"{where}: {name}", False, f"held for layout 2 ({HELD}), and passing: take the hold off")
                else:
                    held.append(where)
                continue
            if why is not None:
                report(f"{where}: {name}", False, why)
            ran += 1
    report(f"host.yaml: {ran} function steps through SQL", ran > 0, "no function step ran")
    print(f"host.yaml: held for layout 2, and failing as they should: {'; '.join(held) or 'none'}")
    # Every function host.yaml calls is ported (#108), so one the extension doesn't register is missing.
    report("host.yaml: every function it calls is registered", not pending, f"not registered: {', '.join(sorted(pending))}")


# Run in a process of its own, which nothing else holds the library open in: no connection kept, no ctypes handle.
CHURN = r"""
import ctypes, sys, apsw

library, rounds = sys.argv[1], int(sys.argv[2])


def mapped():
    # Whether the library is still in the process, or None where this can't be read.
    if sys.platform == "win32":
        import os

        kernel32 = ctypes.WinDLL("kernel32")
        kernel32.GetModuleHandleW.restype = ctypes.c_void_p
        kernel32.GetModuleHandleW.argtypes = [ctypes.c_wchar_p]
        return kernel32.GetModuleHandleW(os.path.basename(library)) is not None
    if sys.platform.startswith("linux"):
        with open("/proc/self/maps", encoding="utf-8") as maps:
            return "libdrivinecypher" in maps.read()
    if sys.platform == "darwin":
        libc = ctypes.CDLL(None)
        libc._dyld_image_count.restype = ctypes.c_uint32
        libc._dyld_get_image_name.restype = ctypes.c_char_p
        libc._dyld_get_image_name.argtypes = [ctypes.c_uint32]
        return any(b"libdrivinecypher" in (libc._dyld_get_image_name(i) or b"") for i in range(libc._dyld_image_count()))
    return None


def used():
    connection = apsw.Connection(":memory:")
    connection.enable_load_extension(True)
    connection.load_extension(library)
    connection.execute("SELECT drivine_gc_collect(), drivine_float_text(1.0 / 3)").fetchall()
    connection.close()


used()
print("mapped", mapped())
for _ in range(rounds):
    used()
connection = apsw.Connection(":memory:")
connection.enable_load_extension(True)
connection.load_extension(library)
print("answers", connection.execute("SELECT drivine_extension_version()").fetchall()[0][0])
"""


def churn(library, version, rounds=200):
    """
    The library stays loaded once its runtime has started, though SQLite closes it with the last connection that loaded
    it: the runtime's own threads, the collector's, run its code after that (drivine-cypher-spec#351). In a process of
    its own, one connection loads and uses it and closes, and the library must still be mapped; then [rounds] more, each
    opened, used and closed in turn, and a last call must answer.
    """
    run = subprocess.run([sys.executable, "-c", CHURN, library, str(rounds)], capture_output=True, text=True, timeout=600)
    lines = dict(line.split(" ", 1) for line in run.stdout.splitlines() if " " in line)
    if lines.get("mapped") != "None":
        check("The library stays loaded once the last connection that loaded it closes", lines.get("mapped"), "True")
    report(f"{rounds} connections, each loading, using and closing it in turn, and the process carries on",
           run.returncode == 0 and lines.get("answers") == version,
           f"exit {run.returncode}, stdout {run.stdout[-300:]!r}, stderr {run.stderr[-600:]!r}")


def main(library, version, host=None):
    if library == "--installed":
        import drivine_cypher_compiler

        library = drivine_cypher_compiler.library_path()
    print(f"apsw {apsw.apswversion()}, SQLite {apsw.sqlite_lib_version()}, loading {library}")
    # First, before this process loads the library itself and so holds it.
    churn(library, version)

    connection = apsw.Connection(":memory:")
    connection.enable_load_extension(True)
    connection.load_extension(library)
    one = lambda sql, c=connection: c.execute(sql).fetchall()[0][0]  # noqa: E731

    check("drivine_extension_version() is the module's version", one("SELECT drivine_extension_version()"), version)
    check("drivine_gc_collect() gives NULL", one("SELECT drivine_gc_collect()"), None)
    check("drivine_gc_heap() is the deferred floor", one("SELECT drivine_gc_heap()"), FLOOR)
    check("drivine_gc_heap(n) sets the floor", one(f"SELECT drivine_gc_heap({2 * FLOOR})"), 2 * FLOOR)
    check("drivine_gc_heap(n) sets it back", one(f"SELECT drivine_gc_heap({FLOOR})"), FLOOR)
    # An exception thrown in a function's body is the statement's error, and the process carries on.
    refused("A function that throws fails its statement", connection, "SELECT drivine_gc_heap(-1)",
            "drivine_gc_heap: the floor is 0 bytes or more, not -1.")
    refused("A function that throws on a text fails its statement", connection, "SELECT drivine_gc_heap('x')",
            "drivine_gc_heap: the floor is a whole number of bytes.")
    check("The connection still answers", one("SELECT drivine_extension_version()"), version)
    # A pattern the platform's regular expressions can't match as Java's do fails its statement, naming what it can't.
    refused("A pattern Kotlin/Native can't match as Java does fails its statement by name", connection, "SELECT 'a' REGEXP '\\Ga'",
            "regexp: \\G is not supported on this platform; rewrite the pattern without it.")
    check("A rewritten pattern matches as Java's does: \\w is Unicode's", one("SELECT 'café' REGEXP '^\\w+\\z'"), 1)
    # A finite float, which host.yaml's steps don't give it: Java's shortest text, not SQLite's 17 digits.
    check("drivine_float_text(1.0 / 3) writes it as Java does", one("SELECT drivine_float_text(1.0 / 3)"),
          "0.3333333333333333")
    if host is not None:
        with open(host, encoding="utf-8") as f:
            host_steps(connection, json.load(f))
    # Deterministic, so a generated column may call it; the GC's, direct-only, so a view may not.
    connection.execute("CREATE TABLE t(a, v AS (drivine_extension_version()))")
    connection.execute("INSERT INTO t(a) VALUES (1)")
    check("A deterministic function serves a generated column", one("SELECT v FROM t"), version)
    connection.execute("CREATE VIEW gc AS SELECT drivine_gc_collect() AS c")
    refused("A direct-only function is refused in a view", connection, "SELECT c FROM gc", "unsafe use of drivine_gc_collect()")

    # A second connection loads it again: the floor a host set stands.
    other = apsw.Connection(":memory:")
    other.enable_load_extension(True)
    one(f"SELECT drivine_gc_heap({3 * FLOOR})")
    other.load_extension(library)
    check("A second connection's load leaves the floor be", one("SELECT drivine_gc_heap()", other), 3 * FLOOR)
    one(f"SELECT drivine_gc_heap({FLOOR})")

    # The C API, from the same path, in the same process.
    lib = ctypes.CDLL(library)
    lib.drivine_compile.argtypes = [ctypes.c_char_p]
    lib.drivine_compile.restype = ctypes.c_void_p
    lib.drivine_free.argtypes = [ctypes.c_void_p]
    lib.drivine_free.restype = None
    lib.drivine_gc_collect.argtypes = []
    lib.drivine_gc_collect.restype = None
    request = json.dumps({"store": "sqlite", "graph": {"name": "g"}, "cypher": "RETURN 1 AS one"})
    answer = lib.drivine_compile(request.encode("utf-8"))
    try:
        compiled = json.loads(ctypes.string_at(answer).decode("utf-8"))
    finally:
        lib.drivine_free(answer)
    check("drivine_compile through ctypes compiles", "sql" in compiled, True)
    # An UNWIND's rows are read before each MATCH after them, which SQLite read innermost, scanning every node of one
    # MATCH for each of the other's: 70 s for 40 rows over 800 nodes (liberation-data/drivine#654).
    cypher = "UNWIND $rows AS row MATCH (a:P {id: row.s}) MATCH (b:P {id: row.d}) RETURN count(*)"
    request = json.dumps({"store": "sqlite", "graph": {"name": "g"}, "cypher": cypher, "parameters": {"rows": [{"s": 1, "d": 2}]}})
    answer = lib.drivine_compile(request.encode("utf-8"))
    try:
        compiled = json.loads(ctypes.string_at(answer).decode("utf-8"))
    finally:
        lib.drivine_free(answer)
    connection.execute("CREATE TABLE g_node (nid INTEGER PRIMARY KEY AUTOINCREMENT, labels TEXT NOT NULL, props TEXT NOT NULL, stamp TEXT, words TEXT)")
    reads = [row[3] for row in connection.execute("EXPLAIN QUERY PLAN " + compiled["sql"], {"_cy_rows": json.dumps([{"s": 1, "d": 2}])}) if row[3].startswith(("SCAN ", "SEARCH "))]
    check("An UNWIND's rows are read before the MATCHes after them", [r.split(" ")[1][0] for r in reads[:3]], ["u", "n", "n"])
    lib.drivine_gc_collect()
    check("drivine_gc_collect through ctypes returns, and SQL still answers", one("SELECT drivine_extension_version()"), version)
    # The compiler's host contract version, as C gives it, is the registered functions' (HostCheck).
    lib.drivine_host_version.argtypes = []
    lib.drivine_host_version.restype = ctypes.c_int
    check("drivine_host_version through ctypes is the registered functions' version", lib.drivine_host_version(),
          one("SELECT drivine_host_version()"))
    connection.close()
    other.close()

    if failures:
        print(f"{len(failures)} of the extension's checks failed.")
        return 1
    print("The extension loads in SQLite, and its functions and the C API answer, in one process.")
    return 0


if __name__ == "__main__":
    if len(sys.argv) not in (3, 4):
        print(__doc__, file=sys.stderr)
        sys.exit(2)
    sys.exit(main(*sys.argv[1:]))
