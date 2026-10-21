#!/usr/bin/env python3
"""Generate/check the small v0.21.1 string-kernel oracle fixture."""
from __future__ import annotations
import hashlib, json, re, shutil, subprocess, sys, tempfile
from pathlib import Path

REPO=Path(__file__).resolve().parent.parent
ROOT=REPO/'fixtures/native-v47/string-kernels'
MANIFEST=ROOT/'string-kernel-manifest.json'
IDENTITY=REPO/'.build-cache/oracle-v0.21.1/oracle-identity.json'
SCHEMA='ladybug4j.string-kernel-fixture-manifest/1'
COVERAGE=['ascii','multibyte','empty','null','long','page-crossing-dictionary','adversarial-repeated-prefix','equals','contains-empty-needle','contains-over-length','native-hashes','invalid-utf8-pure-jvm']
ANSI=re.compile(r'\x1b\[[0-9;?]*[A-Za-z]|\x1b\[[0-9;]*[Hf]|\x1b\[[0-9;]*[ABCDJKsu]|\x1b\][^\x07]*(?:\x07|$)')

def sha(p): return hashlib.sha256(p.read_bytes()).hexdigest()
def run(cmd, *, stdin=None, timeout=120):
    r=subprocess.run(cmd,input=stdin,text=True,stdout=subprocess.PIPE,stderr=subprocess.STDOUT,timeout=timeout)
    if r.returncode: raise SystemExit(f"command failed ({r.returncode}): {' '.join(map(str,cmd))}\n{r.stdout}")
    return r.stdout

def normalize(text, db):
    text=ANSI.sub('',text.replace('\r\n','\n')).replace(str(db),'<db>')
    out=[]
    for raw in text.splitlines():
        line=raw.strip('\r')
        if not line or 'Pipeline' in line or line.startswith(('Current Pipeline','Opening the database','Enter ":help"','Time:')): continue
        out.append(line)
    return '\n'.join(out)+'\n'

def generate():
    ident=json.loads(IDENTITY.read_text())
    binary=REPO/ident['binaryPath']
    if run([str(binary),'--version'],timeout=10).strip()!='Lbug 0.21.1': raise SystemExit('wrong oracle version')
    if ROOT.exists(): shutil.rmtree(ROOT)
    ROOT.mkdir(parents=True)
    db=ROOT/'string-kernel-db'
    with tempfile.TemporaryDirectory() as td:
        td=Path(td); hist=td/'history'; hist.mkdir(); csv=td/'values.csv'
        rows=[(0,''),(1,'ascii'),(2,'café'),(3,'漢字'),(4,'🙂'),(5,'aaaaaaaaaaaaaaaaaaaaaaaaaaaaab'),(6,'a'*400),(7,None)]
        rows += [(i, f"dictionary-{i:05d}-"+'x'*64) for i in range(8,5008)]
        with csv.open('w') as f:
            for i,v in rows:
                if v is None: f.write(f'{i},\n')
                else: f.write(f'{i},"{v}"\n')
        create=f"CREATE NODE TABLE strings(id INT64 PRIMARY KEY, value STRING);\nCOPY strings FROM '{csv}';\nCHECKPOINT;\n:quit\n"
        run([str(binary),str(db),'-p',str(hist)],stdin=create,timeout=180)
        queries=(
            "MATCH (n:strings) WHERE n.id < 8 RETURN n.id, n.value = 'ascii', "
            "contains(n.value, 'aaaaab'), contains(n.value, ''), contains(n.value, 'this needle is deliberately longer than every short value'), hash(n.value) ORDER BY n.id;\n"
            "RETURN hash(''), hash('a'), hash('é'), hash('🙂'), hash('abcdefghijklmnopqrstuvwxyz');\n:quit\n")
        raw=run([str(binary),str(db),'-r','-p',str(hist)],stdin=queries,timeout=60)
    (ROOT/'oracle-queries.raw.txt').write_text(raw)
    (ROOT/'oracle-queries.txt').write_text(normalize(raw,db))
    files={p.name:{'sha256':sha(p),'size':p.stat().st_size} for p in sorted(ROOT.iterdir()) if p.is_file() and p!=MANIFEST}
    manifest={
      'schema':SCHEMA,'nativeTarget':{'tag':'v0.21.1','commit':'17a70e51c31b50d30231da32154d9ff4bef0d95f','storageVersion':47},
      'oracle':{'assetUrl':ident['assetUrl'],'assetSha256':ident['assetSha256'],'reportedVersion':ident['reportedVersion']},
      'database':{'path':'string-kernel-db','rows':len(rows),'sha256':files['string-kernel-db']['sha256'],'notes':'5,000 distinct long entries force dictionary data across pages; edge rows cover empty, null, multibyte, long, and repeated-prefix values'},
      'queries':{'path':'oracle-queries.txt','sha256':files['oracle-queries.txt']['sha256'],'scope':['equals','contains','hash']},
      'coverage':{name:True for name in COVERAGE},'pureJvmOnly':{'invalidUtf8':'StringKernelsTest raw byte arrays; native CLI cannot ingest malformed UTF-8'},'files':files}
    MANIFEST.write_text(json.dumps(manifest,indent=2,ensure_ascii=False)+'\n')
    print('wrote',MANIFEST.relative_to(REPO))

def check():
    m=json.loads(MANIFEST.read_text())
    assert m['schema']==SCHEMA
    assert set(COVERAGE)=={k for k,v in m['coverage'].items() if v}
    actual={p.name for p in ROOT.iterdir() if p.is_file() and p!=MANIFEST}
    assert actual==set(m['files'])
    for name,fact in m['files'].items():
        p=ROOT/name; assert sha(p)==fact['sha256'] and p.stat().st_size==fact['size'],name
    assert m['database']['sha256']==m['files'][m['database']['path']]['sha256']
    print('string-kernel fixtures OK')

if __name__=='__main__':
    check() if sys.argv[1:]==['--check'] else generate()
