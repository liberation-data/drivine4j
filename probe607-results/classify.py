import sys, collections, os
d = sys.argv[1]
rows = {}
for store in ["neo4j", "postgres", "sqlite", "oracle"]:
    p = os.path.join(d, store + ".tsv")
    if not os.path.exists(p):
        print("missing", store); continue
    for line in open(p):
        s, form, fn, kind, outcome, back, cypher = line.rstrip("\n").split("\t")
        rows.setdefault((form, fn, kind), {})[s] = (outcome, back, cypher)

def cls(neo, st, form):
    nf, sf = neo[0].startswith("FAIL"), st[0].startswith("FAIL")
    if nf and sf: return "AGREES"
    if nf and not sf:
        return "LOSS" if form != "READ" else "READNULL"
    if sf and not nf: return "OVER-REFUSAL"
    return "AGREES" if neo[1] == st[1] and (form != "READ" or neo[0] == st[0]) else "DIFF"

counts = collections.Counter()
byfk = collections.defaultdict(collections.Counter)
details = []
for (form, fn, kind), by in sorted(rows.items()):
    neo = by.get("neo4j")
    if not neo: continue
    for s in ["postgres", "sqlite", "oracle"]:
        if s not in by: continue
        c = cls(neo, by[s], form)
        counts[(s, c)] += 1
        if form != "READ":
            byfk[(fn, kind)][(s, c)] += 1
        if c not in ("AGREES",) and not (c == "READNULL"):
            details.append((c, s, form, fn, kind, neo[0][:90], neo[1], by[s][0][:90], by[s][1]))
print("== counts per store (writes; READ shown as READNULL where Neo4j fails a read the store answers)")
for s in ["postgres", "sqlite", "oracle"]:
    print(s, {c: n for (st, c), n in counts.items() if st == s})
print("== per function/kind, write forms, non-agreeing")
for (fn, kind), c in sorted(byfk.items()):
    bad = {k: v for k, v in c.items() if k[1] != "AGREES"}
    if bad: print(fn, kind, dict(bad))
print("== details")
for x in details: print("\t".join(x))
print("== neo4j outcomes on SET per fn/kind")
for (form, fn, kind), by in sorted(rows.items()):
    if form == "SET" and "neo4j" in by: print(fn, kind, by["neo4j"][0][:110], by["neo4j"][1])
