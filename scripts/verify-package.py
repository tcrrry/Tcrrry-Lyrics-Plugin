#!/usr/bin/env python3
"""Artifact validation without running plugin code or claiming device testing."""
import io, json, hashlib, struct, zipfile, sys
from pathlib import Path
root=Path(__file__).resolve().parents[1]
package=Path(sys.argv[1]) if len(sys.argv)>1 else root/('dist/Tcrrry-Lyrics-Plugin-'+json.loads((root/'plugin.json').read_text())['versionName']+'.zip')
manifest=json.loads((root/'plugin.json').read_text())
pins=json.loads((root/'docs/provenance.json').read_text())
with zipfile.ZipFile(package) as archive:
    assert len(archive.namelist())==len(set(archive.namelist()))
    assert all(name in ['plugin.json','code.jar'] or name.startswith(('assets/', 'lib/')) for name in archive.namelist())
    native_libs = sorted(n for n in archive.namelist() if n.startswith('lib/') and not n.endswith('/'))
    assert all(n in {'lib/arm64-v8a/libaudioenhancer_usb.so', 'lib/armeabi-v7a/libaudioenhancer_usb.so'} for n in native_libs), f'Unexpected native library: {native_libs}'
    assert json.loads(archive.read('plugin.json'))==manifest
    for file, expected in pins['files'].items():
        assert hashlib.sha256((root/file).read_bytes()).hexdigest()==expected,file
        if file.startswith('assets/'):
            assert hashlib.sha256(archive.read(file)).hexdigest()==expected,file
    jar=zipfile.ZipFile(io.BytesIO(archive.read('code.jar')))
    classes=set();dexes=[]
    for name in jar.namelist():
        if not name.endswith('.dex'):assert name.startswith('META-INF/');continue
        dexes.append(name);data=jar.read(name);number=lambda offset:struct.unpack_from('<I',data,offset)[0]
        for i in range(number(96)):
            type_id=number(number(100)+i*32)
            string_id=number(number(68)+type_id*4)
            off=number(number(60)+string_id*4)
            while data[off]&128:off+=1
            off+=1;end=data.index(0,off);classes.add(data[off:end].decode())
    assert 'L'+manifest['entryClass'].replace('.','/')+';' in classes
    assert not any(c.startswith(('Ldev/amenhancer/plugin/api/','Ldev/amenhancer/module/','Lcom/google/mlkit/')) for c in classes)
    assert not any(c.startswith(('Lcom/apple/android/music/', 'Lq8/', 'Ldev/amenhancer/plugin/runtime/')) for c in classes), 'Test host/store class leaked into DEX'
    assert 'Lja/i0;' not in classes
    assert 'Landroidx/recyclerview/widget/RecyclerView$D;' not in classes
    assert not any(c.startswith('Lcom/google/android/flexbox/') for c in classes), 'Test Flexbox class leaked into DEX'
    assert not any(c.startswith(('Lcom/kyant/', 'Landroidx/compose/')) for c in classes), 'Host glass or Compose class leaked into DEX'
    assert not any(c.startswith('Landroidx/savedstate/R') for c in classes), 'Test saved-state resources leaked into DEX'
    assert not any(name.startswith(('assets/pure-offline/','assets/bundled-models/')) or (name.startswith('assets/') and name.endswith('.so')) for name in archive.namelist()), 'Translation payload leaked into the main ZIP'
    print(json.dumps({'entryDefined':True,'noTestHostClasses':True,'dexFiles':dexes,'definedClasses':len(classes),'nativeLibs':native_libs,'noSdkDefinitions':True,'noOriginalModuleNamespace':True,'dictionaryPinsMatch':True,'mainContainsTranslationRuntime':False,'optionalTranslationPlugin':'com.tcrrry.translation'},indent=2))
