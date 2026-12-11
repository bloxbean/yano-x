"""Apply each ADR-073 mutant to a worktree, run its tests, record which fail, restore."""
import subprocess, sys, os, glob, re, json, xml.etree.ElementTree as ET
sys.path.insert(0, os.path.dirname(__file__))
from mutants import MUTANTS
wt = sys.argv[1]
only = set(sys.argv[2].split(',')) if len(sys.argv) > 2 else None
out = os.path.join(os.path.dirname(__file__), 'results.json')
results = json.load(open(out)) if os.path.exists(out) else {}
GF = ['-PyanoVersion=0.1.0-pre23-gossip-SNAPSHOT',
      '-PyanoJvmDist=/Users/satya/work/bloxbean/yano-appmsg-gossip/app/build/distributions/yano-0.1.0-pre23-gossip.zip',
      '-PuseMavenLocal=true']
for m in MUTANTS:
    if only and m['id'] not in only:
        continue
    originals = {}
    try:
        for path, old, new in m['edits']:
            full = os.path.join(wt, path)
            text = originals.get(full) or open(full).read()
            originals.setdefault(full, text)
            current = open(full).read()
            assert current.count(old) == 1, (m['id'], path, old[:60])
            open(full, 'w').write(current.replace(old, new))
        record = {'inv': m['inv'], 'what': m['what'], 'runs': []}
        for task, cls in m['tests']:
            module = task.rsplit(':', 1)[0]
            resdir = os.path.join(wt, module.strip(':').replace(':', '/'), 'build/test-results/test')
            for f in glob.glob(os.path.join(resdir, '*%s*.xml' % cls)):
                os.remove(f)
            cmd = ['./gradlew'] + GF + [task, '--offline', '--tests', '*' + cls]
            proc = subprocess.run(cmd, cwd=wt, capture_output=True, text=True)
            fails = []
            total = 0
            for f in glob.glob(os.path.join(resdir, '*%s.xml' % cls)):
                root = ET.parse(f).getroot()
                for tc in root.iter('testcase'):
                    total += 1
                    for fl in list(tc.iter('failure')) + list(tc.iter('error')):
                        msg = (fl.get('message') or fl.text or '').strip().splitlines()
                        fails.append({'test': tc.get('name'), 'message': ' '.join(msg[:3])[:300]})
            compiled = 'Compilation failed' not in proc.stdout + proc.stderr and 'error:' not in proc.stderr
            record['runs'].append({'class': cls, 'tests': total, 'failed': fails, 'compiled': compiled,
                                   'exit': proc.returncode})
            print(m['id'], cls, 'tests', total, 'failed', len(fails), 'exit', proc.returncode, flush=True)
        results[m['id']] = record
        json.dump(results, open(out, 'w'), indent=1)
    finally:
        for full, text in originals.items():
            open(full, 'w').write(text)
