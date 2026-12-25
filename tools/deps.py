"""Fetch the build inputs. Refuse to use an unverified cached file."""
import hashlib, json, subprocess, sys
from pathlib import Path
cache = Path(sys.argv[1])
cache.mkdir(exist_ok=True, parents=True)
for name, item in json.loads(Path(__file__).with_suffix('.json').read_text()).items():
    path = cache / name
    if not path.exists():
        tmp = path.with_suffix('.partial')
        subprocess.run(['curl', '-fsSL', '--retry', '3', '-o', tmp, item['url']], check=True)
    else:
        tmp = path
    if hashlib.sha256(tmp.read_bytes()).hexdigest() != item['sha256']:
        raise SystemExit('SHA-256 mismatch: ' + name)
    if tmp != path:
        tmp.replace(path)
