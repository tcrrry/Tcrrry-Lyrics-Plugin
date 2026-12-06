"""Validate every reflected LyricKt bridge descriptor against the existing Apple APK."""
import json
import sys
import zipfile
from pathlib import Path
from host_dex import dex_classes

root = Path(__file__).resolve().parents[1]
profile = sys.argv[2] if len(sys.argv) > 2 else '7.0.3-1626.json'
contracts = json.loads((root / 'assets/lyrickt' / profile).read_text(encoding='utf-8'))
classes = {}
with zipfile.ZipFile(sys.argv[1]) as apk:
    for name in apk.namelist():
        if name.startswith('classes') and name.endswith('.dex'):
            classes.update(dex_classes(apk.read(name)))
def descriptor(name):
    return {'void': 'V', 'boolean': 'Z', 'int': 'I', 'float': 'F', 'long': 'J'}.get(name) or (
        name.replace('.', '/') if name.startswith('[') else 'L' + name.replace('.', '/') + ';')
checked = 0
for section, members in contracts.items():
    for role, field in members['fields'].items():
        cls = classes[descriptor(field['owner'])]
        assert cls['fields'].get(field['name']) == descriptor(field['type']), (section, role, field)
        assert not cls['field_access'][field['name']] & 8, (section, role, 'static field')
        checked += 1
    for role, method in members['methods'].items():
        signature = method['name'] + '(' + ''.join(map(descriptor, method['parameters'])) + ')' + descriptor(method['returns'])
        cls = classes[descriptor(method['owner'])]
        assert signature in cls['methods'], (section, role, signature)
        flags = cls['method_access'][signature]
        assert bool(flags & 8) == method['static'], (section, role, 'static mismatch')
        assert not flags & (0x40 | 0x1000), (section, role, 'bridge/synthetic')
        assert method.get('invocationOnly') or not flags & 0x400, (section, role, 'abstract')
        checked += 1
print(json.dumps({'apk': str(Path(sys.argv[1]).resolve()), 'exactDescriptorsVerified': checked, 'missing': []}, ensure_ascii=False))
