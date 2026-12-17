"""Verify native lyric contracts against an original host APK."""
import argparse
import importlib.util
from pathlib import Path
import re
import subprocess
import zipfile

import json
import host_dex as host


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('apk', type=Path)
    p.add_argument('--aapt2', type=Path, required=True)
    args = p.parse_args()
    badging = subprocess.check_output([str(args.aapt2), 'dump', 'badging', str(args.apk)], text=True)
    version = re.search(r"versionCode='(1606|1609|1613|1614|1622|1626|1629|1631|1635)' versionName='(7\.0\.(?:0(?:-beta)?|1|3)|7\.1\.0(?:-beta)?)'", badging)
    expected_name = {'1606': '7.0.0-beta', '1609': '7.0.0-beta', '1613': '7.0.0-beta', '1614': '7.0.0', '1622': '7.0.1', '1626': '7.0.3', '1629': '7.1.0-beta', '1631': '7.1.0-beta', '1635': '7.1.0'}
    if "name='com.apple.android.music'" not in badging or not version or expected_name.get(version[1]) != version[2]:
        p.error('Requires original Apple Music 7.0.0-beta / 1606, 1609, 1613, 7.0.0 / 1614, 7.0.1 / 1622, 7.0.3 / 1626, 7.1.0-beta / 1629, 1631, or 7.1.0 / 1635')
    classes = {}
    with zipfile.ZipFile(args.apk) as apk:
        for name in apk.namelist():
            if re.fullmatch(r'classes\d*\.dex', name):
                classes.update(host.dex_classes(apk.read(name)))
    profile = json.loads((Path(__file__).resolve().parents[1]/'assets/host-profiles'/f'{version[2]}-{version[1]}.json').read_text(encoding='utf8'))
    contract = profile.get('pluginLyricsCompatibility', {})
    renames = {k.replace('.', '/'):v.replace('.', '/') for k,v in contract.get('classes', {}).items()}
    def owner_name(name): return renames.get(name, name)
    def descriptor_name(value):
        return re.sub(r'L([A-Za-z0-9_$]+/[^;]+);', lambda m:'L'+owner_name(m[1])+';', value)
    def mapped_field_name(owner, name):
        return contract.get('fields', {}).get(owner.replace('/', '.'), {}).get(name, name)
    checks = 0
    def method(owner, descriptor, static=False):
        nonlocal checks
        checks += 1
        owner, descriptor = owner_name(owner), descriptor_name(descriptor)
        if version[1] in ('1614', '1622', '1626'):
            common = {'w':'x', 'y':'z', 'E':'F', 'N':'O', 'P':'Q', 'Q':'R', 'O':'P', 'v':'w', 'B':'C', 'C':'D'}
            adapter = {'k':'l', 'l':'m'}
            word = {'o0':'p0', 'F':'G', 'i0':'j0', 't0':'u0', 'c0':'d0', 'd0':'e0', 'U':'V', 'b0':'c0', 'W':'X'}
            base_owner = owner_name('com/apple/android/music/player/n1')
            word_owner = owner_name('com/apple/android/music/player/A')
            line_owner = owner_name('com/apple/android/music/player/Y0')
            aliases = dict(common)
            if owner in (word_owner, line_owner):
                aliases.update(adapter)
            if owner == word_owner: aliases.update(word)
            elif owner == line_owner: aliases['U'] = 'V'
            if owner in (base_owner, word_owner, line_owner):
                method_name, rest = descriptor.split('(', 1)
                descriptor = aliases.get(method_name, method_name)+'('+rest
            elif version[1] in ('1622', '1626') and owner == 'q8/X4':
                header_aliases = {'q0': 'p0', 'p0': 'o0'}
                method_name, rest = descriptor.split('(', 1)
                descriptor = header_aliases.get(method_name, method_name)+'('+rest
        c = classes['L'+owner+';']
        if descriptor not in c['methods'] or bool(c['method_access'][descriptor] & 8) != static:
            raise RuntimeError(f'Wrong method contract: {owner}.{descriptor}')
    def field(owner, name, descriptor, static=False):
        nonlocal checks
        checks += 1
        owner, descriptor = owner_name(owner), descriptor_name(descriptor)
        name = mapped_field_name(owner, name)
        c = classes['L'+owner+';']
        if c['fields'].get(name) != descriptor or bool(c['field_access'][name] & 8) != static:
            raise RuntimeError(f'Wrong field contract: {owner}.{name}')
    result = profile.get('lyricResultSubmission')
    if result:
        assert result['contractVersion'] == 1
        required_methods = {'resultSet','resultPost','resultValue','fragmentResume','buildIndex','loadLyrics',
                            'systemLyricsLanguage','pointerGet','pointerAdamId','pointerScript','clear'}
        assert required_methods <= result['methods'].keys()
        assert {'fragmentViewModel','lyricsResult'} <= result['fields'].keys()
        def result_type(name):
            return {'void':'V','boolean':'Z','int':'I','float':'F','long':'J'}.get(name,
                name.replace('.', '/') if name.startswith('[') else 'L'+name.replace('.', '/')+';')
        for entry in result['methods'].values():
            signature = entry['name']+'('+''.join(result_type(t) for t in entry['parameters'])+')'+result_type(entry['returns'])
            method(entry['owner'].replace('.', '/'), signature, entry['static'])
        for entry in result['fields'].values():
            field(entry['owner'].replace('.', '/'), entry['name'], result_type(entry['type']))
    if version[1] in ('1629', '1631', '1635'):
        assert result, '1629+ requires the result submission contract'
        print(f'PASS: {checks} lyrics result submission descriptors for {version[1]}')
        appearance_path = Path(__file__).resolve().parents[1] / f'assets/applemusic-{version[1]}.json'
        appearance = json.loads(appearance_path.read_text(encoding='utf8'))
        appearance_contracts = appearance['indexed']
        for entry in appearance_contracts['methodContracts'].values():
            signature = entry['name']+'('+''.join(result_type(t) for t in entry['parameters'])+')'+result_type(entry['returns'])
            method(entry['owner'].replace('.', '/'), signature, entry['static'])
        for entry in appearance_contracts['fieldContracts'].values():
            field(entry['owner'].replace('.', '/'), entry['name'], result_type(entry['type']))
        method(appearance['playerMoreMenu']['dialogClass'], '<init>(Landroid/content/Context;I)V')
        binding = appearance['audioQualityDialog']
        method(binding['bindingClass'].replace('.', '/'), binding['bindingLookupMethod'] +
            '(Landroid/view/View;)Landroidx/databinding/ViewDataBinding;', True)
        method(binding['bindingClass'].replace('.', '/'), binding['bindingExecuteMethod'] + '()V')
        print(f'PASS: {checks - len(result["methods"]) - len(result["fields"])} appearance descriptors for {version[1]}')
        return
    # Plugin 1.0.4/1.0.5 recovery and geometry seams, beyond the original extension.
    field('q8/p9', 'a0', 'Lcom/apple/android/music/common/views/FullWidthAlphaGradientFlexboxLayout;')
    field('q8/p9', 'Z', 'Lcom/apple/android/music/common/views/FullWidthAlphaGradientFlexboxLayout;')
    for name in ('V', 'W'):
        field('com/apple/android/music/common/views/FullWidthAlphaGradientFlexboxLayout', name, 'Landroid/util/SparseArray;')
    field('q8/Y4', 'e0', 'Landroid/widget/FrameLayout;')
    field('com/apple/android/music/player/fragment/PlayerLyricsViewFragment', 'E0', 'Lcom/apple/android/music/player/fragment/PlayerLyricsViewFragment$x;')
    field('com/apple/android/music/player/fragment/PlayerLyricsViewFragment', 'G0', 'Landroidx/databinding/j;')
    pointer_type = 'Lcom/apple/android/music/ttml/javanative/model/SongInfo$SongInfoPtr;'
    for name, signature in [('B2', '('+pointer_type+'Z)V'), ('F2', '('+pointer_type+')V'), ('o2', '()V')]:
        method('com/apple/android/music/player/fragment/PlayerLyricsViewFragment', name+signature)
    for name in ('m', 'n'): method('ja/i0', name+'(Z)V', True)
    field('z3/w', 'J', 'Landroid/os/Bundle;')
    # Word timing enum and independently adjustable line anticipation.
    processor = 'com/apple/android/music/ttml/javanative/SongInfoTimeProcessorJavaCpp$SongInfoTimeProcessorNative'
    method(processor, 'suggestLineOffset(I)V')
    method(processor, 'getSuggestedLineOffset()I')
    method('com/apple/android/music/ttml/javanative/model/SongInfo$SongInfoNative', 'getTiming()J')
    for name in ('None', 'Line', 'Word'):
        field('Ek/a', name, 'LEk/a;', static=True)
    method('com/apple/android/music/ttml/f', 'a()Lcom/apple/android/music/ttml/SongInfoTimeProcessor;')
    method('com/apple/android/music/player/fragment/PlayerLyricsViewFragment', 'd2(Lcom/apple/android/music/player/fragment/PlayerLyricsViewFragment;I)V', static=True)
    # Immediate reanchoring reuses the native current-ID scroll callback after layout.
    lyrics = 'com/apple/android/music/player/fragment/PlayerLyricsViewFragment'
    method(lyrics, 'onResume()V')
    if version[1] == '1609':
        field('q8/X4', 'o0', 'Landroid/widget/ImageView;')
        checks += 1
        constructors = classes['Lq8/X4;']['methods']
        if not any(name.startswith('<init>(') for name in constructors):
            raise RuntimeError('Missing 1609 lyrics binding constructor for early menu anchor')
    field(lyrics, 'n0', 'Lq8/Y4;')
    field('q8/Y4', 'f0', 'Landroidx/recyclerview/widget/RecyclerView;')
    # Header refresh must not depend on native lyrics availability.
    method('q8/Y4', 'q0(Lcom/apple/android/music/model/PlaybackItem;)V')
    method('q8/Y4', 'p0(Lcom/apple/android/music/model/CollectionItemView;)V')
    method('androidx/databinding/ViewDataBinding', 'n()V')
    # Replay the page's own listener to recover its item, duration and lyric document together.
    field('com/apple/android/music/player/fragment/e', 'g0', 'Lcom/apple/android/music/player/fragment/e$d;')
    method('com/apple/android/music/player/fragment/e$d', 'onMediaMetadataChanged(Lz3/w;)V')
    method('androidx/recyclerview/widget/RecyclerView', 'getScrollState()I')
    field(lyrics, 'h1', 'Lcom/apple/android/music/ttml/javanative/model/SongInfo$SongInfoPtr;')
    field(lyrics, 'p0', 'Lcom/apple/android/music/player/n1;')
    field(lyrics, 'V0', 'Z')
    if version[1] == '1626':
        if mapped_field_name(lyrics, 'V0') != 'T0':
            raise RuntimeError('1626 follow flag V0 must map to T0 (not share-suppress U0)')
        if mapped_field_name(lyrics, 'W0') != 'U0':
            raise RuntimeError('1626 share-suppress flag W0 must map to U0')
        if mapped_field_name(lyrics, 'E0') != 'C0':
            raise RuntimeError('1626 timed state E0 must map to C0 (not static D0)')
        if mapped_field_name(lyrics, 'F0') != 'D0':
            raise RuntimeError('1626 static state F0 must map to D0')
        if mapped_field_name(lyrics, 'G0') != 'E0':
            raise RuntimeError('1626 observable state G0 must map to E0')
        field(lyrics, 'W0', 'Z')
        field(lyrics, 'F0', 'Lcom/apple/android/music/player/fragment/PlayerLyricsViewFragment$x;')
    elif version[1] == '1622':
        if mapped_field_name(lyrics, 'V0') != 'U0':
            raise RuntimeError('1622 follow flag V0 must map to U0')
        if mapped_field_name(lyrics, 'E0') != 'D0':
            raise RuntimeError('1622 timed state E0 must map to D0')
        if mapped_field_name(lyrics, 'F0') != 'E0':
            raise RuntimeError('1622 static state F0 must map to E0')
        if mapped_field_name(lyrics, 'G0') != 'F0':
            raise RuntimeError('1622 observable state G0 must map to F0')
        field(lyrics, 'F0', 'Lcom/apple/android/music/player/fragment/PlayerLyricsViewFragment$x;')
    if version[1] in ('1622', '1626'):
        method(lyrics, 's2()V')
        method(lyrics, 'e2(Lcom/apple/android/music/player/fragment/PlayerLyricsViewFragment;I)Z', True)
        method('com/apple/android/music/player/n1', 'Q(Z)V')
        w_cls = classes['L'+lyrics+'$w;']
        w_bools = [n for n, d in w_cls['fields'].items() if d == 'Z' and not (w_cls['field_access'][n] & 8)]
        expected_w = ['h0'] if version[1] == '1626' else ['i0']
        if w_bools != expected_w:
            raise RuntimeError(f'Unexpected {version[1]} PLVF$w scroll-lock boolean fields: {w_bools}')
        rv_cls = classes['Landroidx/recyclerview/widget/RecyclerView;']
        rv_pos = [m for m, acc in rv_cls['method_access'].items() if (acc & 8) and m.endswith('(Landroid/view/View;)I')]
        if len(rv_pos) != 1:
            raise RuntimeError(f'Unexpected RecyclerView static (View)I methods: {rv_pos}')
    field(lyrics, 'Z0', 'Lcom/apple/android/music/player/fragment/L;')
    method('com/apple/android/music/player/n1', 'w()Ljava/util/TreeSet;')
    method('com/apple/android/music/player/fragment/L', 'b(II)V')
    method('com/apple/android/music/player/n1', 'N()V')
    method('com/apple/android/music/player/n1', 'P(Z)V')
    # Seek re-entry uses Apple's own O notifications and native ItemAnimator completion.
    method('com/apple/android/music/player/n1', 'O(Ljava/util/List;I[Landroid/util/Pair;)V')
    method('com/apple/android/music/player/A', 'O(Ljava/util/List;I[Landroid/util/Pair;)V')
    method('com/apple/android/music/player/A', 'v()V')
    method('lc/A', 'f()V')
    field(lyrics, 't0', 'Lcom/apple/android/music/player/fragment/PlayerLyricsViewFragment$u;')
    method('androidx/recyclerview/widget/RecyclerView$k', 'h(Landroidx/recyclerview/widget/RecyclerView$k$a;)Z')
    method('androidx/recyclerview/widget/RecyclerView$k$a', 'a()V')
    seek_key = owner_name('com/apple/android/music/player/n1')+'$a'
    for name in ('WORD_HIGHLIGHT_IDS', 'BG_WORD_HIGHLIGHT_IDS', 'PLAYBACK_POSITION'):
        field(seek_key, name, 'L'+seek_key+';', static=True)
    method('com/apple/android/music/ttml/javanative/model/LyricsLine$LyricsLineNative',
           'getBackgroundWords()Lcom/apple/android/music/ttml/javanative/model/LyricsWordVector;')
    method('com/apple/android/music/ttml/javanative/model/LyricsWord$LyricsWordNative', 'getWordId()I')
    method('com/apple/android/music/ttml/javanative/model/LyricsWord$LyricsWordNative', 'isWhitespace()Z')
    method('com/apple/android/music/ttml/javanative/model/LyricsTiming', 'getEnd()I')
    # Independent replay recovery must include inherited public interface methods,
    # not just declarations on the fragment and its superclass chain.
    def inherited_public(owner, descriptor):
        nonlocal checks
        checks += 1
        owner, descriptor = owner_name(owner), descriptor_name(descriptor)
        pending, seen = ['L'+owner+';'], set()
        while pending:
            current = pending.pop()
            if current in seen or current not in classes:
                continue
            seen.add(current)
            contract = classes[current]
            if descriptor in contract['methods'] and contract['method_access'][descriptor] & 1:
                return current
            pending.extend(contract['interfaces'])
            pending.append(contract['super'])
        raise RuntimeError(f'Missing inherited public method: {owner}.{descriptor}')
    inherited_public('J4/w', 'i0()Lz3/w;')
    for descriptor in ('seekTo(J)V', 'seekTo(IJ)V'):
        inherited_public('J4/w', descriptor)
    inherited_public(lyrics+'$u', 'h(Landroidx/recyclerview/widget/RecyclerView$k$a;)Z')
    inherited_public(lyrics+'$u', 'f()V')
    if version[1] in ('1622', '1626'):
        for callback, capture in (('com/apple/android/music/collection2/fragment/b', 'c'), ('Ba/u', 'b')):
            method(callback, 'invoke()Ljava/lang/Object;')
            field(callback, 'a', 'I')
            field(callback, capture, 'Ljava/lang/Object;')
        for command in ('N', 'K'):
            method('com/apple/android/music/player/L0', command +
                   '(Lcom/apple/android/music/model/CollectionItemView;LF9/a;Landroid/content/Context;ZLjava/lang/String;)V',
                   static=True)
        field('q8/X4', 'o0', 'Landroid/widget/ImageView;')
        method('com/apple/android/music/player/fragment/b0', 'onClick(Landroid/view/View;)V')
        field('com/apple/android/music/player/fragment/b0', 'a', 'Lcom/apple/android/music/player/fragment/PlayerLyricsViewFragment;')
    getter = 'getMediaBrowser()LJ4/w;'
    resolved_getter = descriptor_name(getter)
    if inherited_public(lyrics, getter) != 'Lia/a$c;':
        raise RuntimeError('Inspect changed native playback interface getter')
    if classes['Lia/a$c;']['method_access'][resolved_getter] & 0x400:
        raise RuntimeError('Playback interface getter is no longer a default method')
    for descriptor in ('getCurrentPosition()J', 'isPlaying()Z', 'getPlaybackState()I'):
        inherited_public('J4/w', descriptor)
    field('com/apple/android/music/player/fragment/l', 'X', 'Landroid/os/Handler;')
    method(lyrics, 'y2(I)J')
    method('androidx/recyclerview/widget/RecyclerView$f', 'g()V')
    field(lyrics, 'b1', 'Lcom/apple/android/music/ttml/f;')
    names = ('f', 'g', 'n', 'p', 'r')
    for field_name, callback in zip(('c1', 'd1', 'e1', 'f1', 'g1'), names):
        field(lyrics, field_name, 'L'+lyrics+'$'+callback+';')
    method('com/apple/android/music/ttml/f', 'c(Lcom/apple/android/music/ttml/javanative/model/SongInfo$SongInfoPtr;J'+
           ''.join('L'+lyrics+'$'+name+';' for name in names)+')J')
    method('com/apple/android/music/ttml/f', 'd(Lcom/apple/android/music/ttml/javanative/model/SongInfo$SongInfoPtr;'+
           ''.join('L'+lyrics+'$'+name+';' for name in names)+')J')
    # Idle return redirects only the explicit native u1 call to RecyclerView's own scroller.
    field(lyrics, 's0', 'L'+lyrics+'$w;')
    field(lyrics, 't0', 'L'+lyrics+'$u;')
    method('androidx/recyclerview/widget/LinearLayoutManager', 'u1(II)V')
    method('androidx/recyclerview/widget/RecyclerView', 'u0(I)V')
    method('androidx/recyclerview/widget/t', 'i(Landroid/view/View;I)I')
    method('androidx/recyclerview/widget/t', 'e(Landroid/view/View;Landroidx/recyclerview/widget/RecyclerView$z;Landroidx/recyclerview/widget/RecyclerView$y$a;)V')
    field('androidx/recyclerview/widget/RecyclerView$y', 'a', 'I')
    field('androidx/recyclerview/widget/RecyclerView$y', 'b', 'Landroidx/recyclerview/widget/RecyclerView;')
    method('androidx/recyclerview/widget/RecyclerView$y$a', 'b(IIILandroid/view/animation/BaseInterpolator;)V')
    field('androidx/recyclerview/widget/RecyclerView$k', 'e', 'J')
    field('lc/A', 'w', 'Landroid/view/animation/PathInterpolator;', True)
    # Visibility/emphasis interlock listens to the same selected-state observer as Apple.
    method('com/apple/android/music/player/fragment/PlayerLyricsViewFragment$37', 'onChanged(Ljava/lang/Boolean;)V')
    method('com/apple/android/music/player/viewmodel/PlayerLyricsViewModel', 'getPronunciationSelectedLiveResult()Landroidx/lifecycle/G;')
    method('androidx/lifecycle/G', 'getValue()Ljava/lang/Object;')
    field('com/apple/android/music/player/fragment/PlayerLyricsViewFragment', 'o1', 'Lcom/apple/android/music/player/viewmodel/PlayerLyricsViewModel;')
    base = 'com/apple/android/music/player/n1'
    adapter = 'com/apple/android/music/player/A'
    flex = 'Lcom/apple/android/music/common/views/FullWidthAlphaGradientFlexboxLayout;'
    holder = 'Landroidx/recyclerview/widget/RecyclerView$D;'
    field(adapter+'$a', 'G', 'Landroid/util/ArrayMap;')
    field('com/apple/android/music/player/viewmodel/PlayerLyricsViewModel$e', 'a', 'I')
    method(adapter, 'o0(I)Z')
    method(adapter, 'F('+holder+')V')
    method('androidx/recyclerview/widget/RecyclerView$D', 'd()I')
    for name in ('i0', 't0'):
        method(adapter, name+'(Lcom/apple/android/music/player/A$a;I)V')
    checks += 1
    if 'smoothScrollToPosition(I)V' in classes['Landroidx/recyclerview/widget/RecyclerView;']['methods']:
        raise RuntimeError('1606 RecyclerView recovery contract changed: inspect the native method')
    word = 'com/apple/android/music/ttml/javanative/model/LyricsWord$LyricsWordNative'
    method(word, 'getHtmlLineText()Ljava/lang/String;')
    word_ptr = 'com/apple/android/music/ttml/javanative/model/LyricsWord$LyricsWordPtr'
    word_vector = 'com/apple/android/music/ttml/javanative/model/LyricsWordVector'
    method(word, 'getWordId()I')
    method('com/apple/android/music/player/u', 'onAnimationUpdate(Landroid/animation/ValueAnimator;)V')
    method('com/apple/android/music/player/A', 'c0(FLcom/apple/android/music/common/views/FullWidthAlphaGradientFlexboxLayout;Lcom/apple/android/music/common/views/FullWidthAlphaGradientFlexboxLayout$a;Lcom/apple/android/music/player/viewmodel/PlayerLyricsViewModel$e;Landroidx/databinding/ViewDataBinding;Z)F', static=True)
    method('com/apple/android/music/player/A', 'd0(Ljava/lang/Integer;[Lcom/apple/android/music/common/views/FullWidthAlphaGradientFlexboxLayout$a;Lcom/apple/android/music/player/viewmodel/PlayerLyricsViewModel$e;Ljava/util/List;Lcom/apple/android/music/common/views/FullWidthAlphaGradientFlexboxLayout;ZZZI)Ljava/util/ArrayList;')
    method(word, 'getLyricsLine()Lcom/apple/android/music/ttml/javanative/model/LyricsLine$LyricsLinePtr;')
    method(word_ptr, 'get()L'+word+';')
    method(word_vector, 'size()J')
    method(word_vector, 'get(J)L'+word_ptr+';')
    checks += 1
    if classes['L'+word+';']['super'] != 'Lcom/apple/android/music/ttml/javanative/model/LyricsTiming;':
        raise RuntimeError('Native word timing superclass changed')
    for name in ('getBegin', 'getEnd'):
        method('com/apple/android/music/ttml/javanative/model/LyricsTiming', name+'()I')
    method(adapter, 'U(Ljava/lang/String;'+flex+'IZI)V')
    method(adapter, 'b0(Lcom/apple/android/music/ttml/javanative/model/LyricsWordVector;Landroid/util/ArrayMap;'+flex+'IIZZ)Landroid/util/ArrayMap;')
    method(adapter, 'y()Lcom/apple/android/music/ttml/javanative/model/SongInfo$SongInfoPtr;')
    method(adapter, 'f(I)I')
    method(adapter, 'E(IZ)I')
    method(adapter, 'k('+holder+'I)V')
    method(adapter, 'l('+holder+'ILjava/util/List;)V')
    method(base, 'B()Z')
    field(adapter, 'p', 'Lcom/apple/android/music/ttml/j;')
    for name in ('d','e'): field(base, name, 'Z')
    for name in ('h','i'): field(base, name, 'Ljava/lang/String;', True)
    field(base+'$b', 'y', 'Ljava/util/LinkedHashSet;')
    field(base+'$b', 'v', 'Ljava/lang/String;')
    field('androidx/recyclerview/widget/RecyclerView$D', 'a', 'Landroid/view/View;')
    method('com/apple/android/music/ttml/j', 'a(I)Lcom/apple/android/music/ttml/javanative/model/LyricsLine$LyricsLinePtr;')
    method('com/apple/android/music/ttml/javanative/model/LyricsLine$LyricsLinePtr', 'get()Lcom/apple/android/music/ttml/javanative/model/LyricsLine$LyricsLineNative;')
    line = 'com/apple/android/music/ttml/javanative/model/LyricsLine$LyricsLineNative'
    method(line, 'getLineId()I')
    method(line, 'getWords()Lcom/apple/android/music/ttml/javanative/model/LyricsWordVector;')
    for name in ('getHtmlPronunciationLineText', 'getHtmlPronunciationBackgroundVocalsLineText'):
        method(line, name+'()Ljava/lang/String;')
    line_adapter = 'com/apple/android/music/player/Y0'
    method(line_adapter, 'y()Lcom/apple/android/music/ttml/javanative/model/SongInfo$SongInfoPtr;')
    method(line_adapter, 'f(I)I')
    method(line_adapter, 'k('+holder+'I)V')
    method(line_adapter, 'l('+holder+'ILjava/util/List;)V')
    method(line_adapter, 'U(Lcom/apple/android/music/player/Y0$j;I)V')
    field(base+'$b', 'u', 'Landroidx/databinding/ViewDataBinding;')
    for name in ('b0', 'Z', 'a0'):
        field('q8/l9', name, 'Lcom/apple/android/music/common/views/CustomTextView;')
    # Style interception relies on the actual auxiliary class inheriting framework setters.
    checks += 1
    auxiliary_type = 'Lcom/apple/android/music/common/views/CustomTextView;'
    while auxiliary_type in classes:
        contract = classes[auxiliary_type]
        if any(m.startswith(('setAlpha(', 'setTextColor(')) for m in contract['methods']):
            raise RuntimeError('Auxiliary view overrides guarded framework setters: '+auxiliary_type)
        auxiliary_type = contract['super']
    if auxiliary_type != 'Landroid/widget/TextView;':
        raise RuntimeError('Auxiliary view does not inherit guarded TextView setters')
    constraints = 'androidx/constraintlayout/widget/ConstraintLayout$b'
    method(constraints, '<init>(Landroid/view/ViewGroup$LayoutParams;)V')
    for name in ('i','j','k','l','t','v'): field(constraints, name, 'I')
    # Ruby word layout reads FlexboxLayout$a FlexItem fields k (wrapBefore) and c (flexShrink).
    flex_lp = 'com/google/android/flexbox/FlexboxLayout$a'
    field(flex_lp, 'k', 'Z')
    field(flex_lp, 'c', 'F')
    if version[1] in ('1622', '1626'):
        method(flex_lp, 'K()Z')
        method(flex_lp, 'y()F')
    else:
        method(flex_lp, 'M()Z')
        method(flex_lp, 'x()F')
    # Research against the SHA-pinned 1606 mapper: these subtitle bindings
    # derive from the two types accepted by A.U; ruby word bindings do not.
    for concrete, parent in (('E9', 'D9'), ('c9', 'b9')):
        checks += 1
        mapped_concrete = owner_name('q8/'+concrete)
        mapped_parent = owner_name('q8/'+parent)
        if classes['L'+mapped_concrete+';']['super'] != 'L'+mapped_parent+';':
            raise RuntimeError('Native auxiliary subtitle binding changed: '+concrete)
    vector = 'com/apple/android/mediaservices/javanative/common/StringVector$StringVectorNative'
    method(vector, 'size()J')
    method(vector, 'get(J)Ljava/lang/String;')
    method('com/apple/android/music/playback/util/LocaleUtil', 'matchToSystemLyricsScript(L'+vector+';)Ljava/lang/String;', True)
    resources = subprocess.check_output([str(args.aapt2), 'dump', 'resources', str(args.apk)], text=True, encoding='utf-8', errors='replace')
    if version[1] in ('1613', '1614', '1622', '1626'):
        # The merged optional queue controls retain their exact named API.
        queue = 'com/apple/android/music/playback/queue/'
        manager, provider = queue+'LocalPlaybackQueueManager', queue+'PlaybackQueueItemProvider'
        for name in ('addItems', 'addItemsInternal'):
            method(manager, name+'(L'+provider+';I)V')
        for signature in ('sendAllModeChangedMessage()V','setRepeatMode(I)V','getRepeatMode()I',
                          'setCurrentIndex(I)V','getItemCount()I','getCurrentIndex()I',
                          'canSetRepeatMode()Z','getQueueUUID()Ljava/util/UUID;',
                          'setRepeatModeInternal(I)V','setShuffleModeInternal(IZ)V',
                          'getShuffleMode()I','canSetShuffleMode()Z'):
            method(manager, signature)
        for name, descriptor in [('repeatMode','I'),('softQueueProvider','L'+provider+';'),
                                 ('providersById','Landroid/util/SparseArray;'),('workHandler','Landroid/os/Handler;')]:
            field(manager,name,descriptor)
        for signature in ('getId()I','getItemCount()I','isDynamic()Z','isMirroringRemoteQueue()Z'):
            method(provider,signature)
        model='com/apple/android/music/playback/model/'
        method(manager,'getItemAtIndex(I)L'+model+'PlayerQueueItem;')
        method(model+'PlayerQueueItem','getItem()L'+model+'PlayerMediaItem;')
        method(model+'PlayerQueueItem','getPlaybackQueueId()J')
        for signature in ('getDuration()J','isLiveRadio()Z','isRadioEpisode()Z','isMediaKindVideo()Z',
                          'isFromContinuousPlayback()Z','isPlayableContent()Z','getTitle()Ljava/lang/String;'):
            method(model+'PlayerMediaItem',signature)
        for signature in ('isLiveRadio()Z','hasStreamItem()Z'):
            method(queue+'BaseRadioPlaybackQueueItemProvider',signature)
        assert classes['L'+owner_name('q8/j8')+';']['super']=='L'+owner_name('q8/i8')+';'
        invalidate_sig = 'x()V' if version[1] in ('1622', '1626') else 'z()V'
        for signature in ('l()V','a(Landroid/view/View;I)V', invalidate_sig):
            method('q8/j8',signature)
        for name in ('id/button_repeat','id/button_off','id/button_on','drawable/nowplaying_repeat','drawable/nowplaying_repeatone',
                     'color/white','string/repeat','string/repeat_once','string/off'):
            checks += 1
            assert re.search(r'resource 0x[0-9a-f]+ '+name+r'\b', resources), name
    for name in ('layout/lyrics_word_karaoke','layout/lyrics_word_karaoke_bg',
                 'layout/lyrics_translation_line_karaoke','layout/lyrics_bg_translation_line_karaoke',
                 'color/white_alpha_35','id/translations_button','id/translations_popup_menu',
                 'id/message_lyrics_process_events'):
        checks += 1
        if not re.search(r'resource 0x[0-9a-f]+ '+name+r'\b', resources):
            raise RuntimeError(f'Missing extension resource: {name}')
    print(f'PASS: {checks} pronunciation/menu extension contracts for {version[1]}')


if __name__ == '__main__':
    main()
