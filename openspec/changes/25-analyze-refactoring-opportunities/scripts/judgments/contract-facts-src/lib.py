import os, re, glob
import os
REPO = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), *[".."] * 6))
PKG = "src/main/java/io/github/semyonsinchenko/ladybug4j"
MODS = ["common","parser","binder","catalog","function","planner","optimizer","storage","transaction","expression","processor","graph","main","tools","codegen"]
def full(short):
    mod = short.split("/")[0]
    return f"{mod}/{PKG}/{short}"
_cache = {}
def lines(rel):
    if rel not in _cache:
        with open(os.path.join(REPO, rel), encoding="utf-8") as f:
            _cache[rel] = f.read().split("\n")
    return _cache[rel]
def site(short, regex, after=None, nth=1):
    rel = full(short)
    ls = lines(rel)
    start = 0
    if after:
        for i, l in enumerate(ls):
            if re.search(after, l):
                start = i; break
        else:
            raise SystemExit(f"after not found {short} {after}")
    k = 0
    for i in range(start, len(ls)):
        if re.search(regex, ls[i]):
            k += 1
            if k == nth:
                return f"{rel}:{i+1}"
    raise SystemExit(f"not found {short} {regex} after={after}")
MAIN_FILES = []
for m in MODS:
    MAIN_FILES += glob.glob(f"{REPO}/{m}/src/main/java/**/*.java", recursive=True)
TEST_FILES = []
for m in MODS:
    for ss in ("test", "testFixtures"):
        TEST_FILES += glob.glob(f"{REPO}/{m}/src/{ss}/java/**/*.java", recursive=True)
def text(path):
    if path not in _cache:
        with open(path, encoding="utf-8") as f:
            _cache[path] = f.read().split("\n")
    return "\n".join(_cache[path])
FIXTURE_RE = re.compile(r"native-v47|[A-Z][A-Za-z]*Fixtures\.|FormatLedger|WalLedger|fixtures/")
def readers(pattern, exclude_defs=(), require=None):
    return ("R", pattern, tuple(exclude_defs), require)
def readers_now(pattern, exclude_defs=(), require=None):
    rx = re.compile(pattern)
    ex = {os.path.join(REPO, d.split(":")[0]) for d in exclude_defs}
    names = []
    for p in MAIN_FILES:
        if p in ex: continue
        t = text(p)
        if require and not re.search(require, t): continue
        if rx.search(t):
            names.append(os.path.basename(p)[:-5])
    names = sorted(set(names))
    return f"{len(names)}: " + (",".join(names[:5]) if names else "-")
def tests(pattern, require=None, limit=3):
    if pattern is None: return "-"
    rx = re.compile(pattern)
    fx, unit = [], []
    for p in TEST_FILES:
        t = text(p)
        if require and not re.search(require, t): continue
        if rx.search(t):
            n = os.path.basename(p)[:-5]
            (fx if FIXTURE_RE.search(t) else unit).append(n)
    fx = sorted(set(fx)); unit = sorted(set(unit))
    out = [f"{n}[fixture]" for n in fx[:limit]]
    if len(out) < limit:
        out += [f"{n}[unit]" for n in unit[:limit-len(out)]]
    return ",".join(out) if out else "-"
