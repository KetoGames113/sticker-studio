#!/usr/bin/env python3
"""Builds manifest.json: the app reads it to download only what changed (studio + packs)."""
import hashlib, json, os, re, zipfile, glob

def sha(p):
    return hashlib.sha256(open(p, 'rb').read()).hexdigest()

studio = 'studio/studio.html'
html = open(studio, encoding='utf-8').read()
m = re.search(r'<meta name="min-apk" content="(\d+)"', html)
manifest = {
    'studio': {'file': studio, 'sha': sha(studio), 'minApk': int(m.group(1)) if m else 1},
    'packs': [],
}
for p in sorted(glob.glob('packs/*.wastickers') + glob.glob('packs/*.zip')):
    name = os.path.splitext(os.path.basename(p))[0]
    try:
        with zipfile.ZipFile(p) as z:
            if 'title.txt' in z.namelist():
                name = z.read('title.txt').decode('utf-8', 'ignore').strip().splitlines()[0] or name
    except Exception as e:
        print('skip (not a zip):', p, e)
        continue
    manifest['packs'].append({'file': p, 'sha': sha(p), 'name': name, 'size': os.path.getsize(p)})

new = json.dumps(manifest, ensure_ascii=False, indent=2) + '\n'
old = open('manifest.json', encoding='utf-8').read() if os.path.exists('manifest.json') else ''
if new != old:
    open('manifest.json', 'w', encoding='utf-8').write(new)
    print('manifest.json updated')
else:
    print('manifest.json unchanged')
