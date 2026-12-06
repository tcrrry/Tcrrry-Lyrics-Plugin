"""Vendor the exact AM++ prerelease renderer; do not download or install a host."""
import hashlib
import json
import shutil
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
UPSTREAM = Path(sys.argv[1])
COMMIT = 'fda5ab2d5f0dbccab3a247500399760ad3945ec4'
assert subprocess.check_output(['git', '-C', str(UPSTREAM), 'rev-parse', 'HEAD'], text=True).strip() == COMMIT
destination = ROOT / 'lyrics'
shutil.copytree(UPSTREAM / 'lyrics', destination, dirs_exist_ok=True)
pins = {}
for path in sorted(destination.rglob('*')):
    if path.is_file():
        original = path.read_bytes()
        pins[path.relative_to(ROOT).as_posix()] = hashlib.sha256(original).hexdigest()
        if path.suffix in ('.kt', '.kts', '.md'):
            path.write_text(original.decode().replace('io.github.kid141252010.fantastic.lyrics', 'com.tcrrry.lyrics.lyrickt'), encoding='utf-8')
profile = json.loads((UPSTREAM / 'host-applemusic/src/main/resources/host-profiles/7.0.3-1626.json').read_text())
contracts = {}
for name, methods, fields in [
    ('fragmentLyricsRuntime', ['createView', 'resume', 'destroyView', 'getView'], ['binding', 'recycler', 'gradients', 'installedPointer']),
    ('lyricsComponent', ['mediaBrowser', 'mediaPosition', 'isPlaying', 'playWhenReady', 'seek', 'play', 'playerEvents', 'hasPlayerEvent', 'addChromeScrollListener', 'removeChromeScrollListener', 'chromeScrollState', 'chromeScrolled'], ['listenerFragment', 'playerEventFlags', 'chromeScrollListeners', 'nativeAdapter', 'translationSelected', 'pronunciationSelected']),
]:
    contracts[name] = { 'methods': { k: profile[name]['methods'][k] for k in methods }, 'fields': { k: profile[name]['fields'][k] for k in fields } }
asset = ROOT / 'assets/lyrickt/7.0.3-1626.json'
asset.parent.mkdir(parents=True, exist_ok=True)
asset.write_text(json.dumps(contracts, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
notice = ROOT / 'assets/documentation/LyricKt-LICENSE.txt'
notice.parent.mkdir(parents=True, exist_ok=True)
shutil.copyfile(destination / 'LICENSE', notice)
(ROOT / 'docs/LYRICKT-UPSTREAM.json').write_text(json.dumps({ 'repository': 'https://github.com/Zennmn/AM-plus-plus', 'commit': COMMIT, 'tag': 'v1.7.1-lyrics.1', 'relocation': 'io.github.kid141252010.fantastic.lyrics -> com.tcrrry.lyrics.lyrickt', 'originalSha256': pins, 'contractSha256': hashlib.sha256(asset.read_bytes()).hexdigest() }, indent=2) + '\n', encoding='utf-8')
print('Vendored pinned renderer, tests, license and exact 1626 contracts')
