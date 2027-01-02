# Third-party notices

## Vendored LyricKt / Fantastic lyrics renderer (preview)

The `lyrics/` module and its regression tests are copied from Zennmn/AM-plus-plus
tag `v1.7.1-lyrics.1`, commit `fda5ab2d5f0dbccab3a247500399760ad3945ec4`.
This exact vendored directory contains an Apache-2.0 LICENSE, preserved in
`lyrics/LICENSE` and in the plugin at `assets/documentation/LyricKt-LICENSE.txt`.
Its README identifies Fantastic-Android's 2026-11-29 lyrics module as its source.
Kotlin namespaces are relocated to `com.tcrrry.lyrics.lyrickt` to prevent
class-loader collisions. Original file hashes and the exact source revision are
recorded in `docs/LYRICKT-UPSTREAM.json`; the source ZIP includes the complete module.
The SDK mounting adapter is new plugin code using exact Apple Music 1626 descriptors
from the same AM++ revision. No upstream host APK is bundled or installed.

## AM++ and Tcrrry v1.5

AM++ host and SDK project: [Zennmn/AM-plus-plus](https://github.com/Zennmn/AM-plus-plus),
GPL-3.0. Thanks to its original author and contributors. This repository is a
third-party plugin maintained by Tcrrry, not an official AM++ release. Original
source headers, bundled material licenses and pinned provenance remain intact.

This independent plugin derives its lyric engine from AM++ (bbelluga) and Tcrrry's
AMPP Lyrics v1.5. It retains their GPL-3.0 source and copyright notices. The full
GPL is in `LICENSE`. Provenance is in `docs/MIGRATION.md` and `docs/provenance.json`.
The SDK API JAR is compile-only; the author's PluginStore source is test-only.

## AM++ glass settings backdrop

The settings dialog uses the AM++ host's Kyant Backdrop rendering interface.
`lib/ampp-backdrop-host.jar` is a compile-only API reference built from
Zennmn/AM-plus-plus commit
`75dde33e51c6c724c4697d25f5c7788b3e7a8099`; they are not bundled into
the plugin DEX. The original AndroidLiquidGlass project by Kyant is licensed
under Apache-2.0; its license is preserved in
`assets/licenses/AndroidLiquidGlass.txt`.

The standalone Compose host and window-capture technique were adapted from
Kifranei/AM-plus-plus-media-plugin (GPL-3.0). Additionally, the optional
"Kifranei 媒体插件（移植）" appearance toggle incorporates visual enhancements
(Liquid Glass player menus and dialogs, iOS media output controls, player handle
& system corners, and player volume bar) from Kifranei/AM-plus-plus-media-plugin
and preserves its icon attribution in `assets/licenses/AppleMusicOutputIcons.txt`.

Settings selection strips call AM++'s actual `LiquidBottomTabs` and
`LiquidBottomTab`, with their native drag selection and release animations.
The compile-only reference `lib/ampp-liquid-controls-host.jar` is pinned to the
AM++ commit above. Dialogs use a shared, pre-blurred native snapshot with an
artwork-adaptive wash for readability. The offscreen blur uses Android's
HardwareRenderer / RenderEffect APIs following the framework migration guide:
https://developer.android.com/guide/topics/renderscript/migrate
Ordinary actions retain lightweight native surfaces
and whole-View press feedback. Slider and list gestures remain native. Selection
text is rendered inside the actual glass component; native sizing, accessible
labels, fallback controls and saved settings remain available.

## Kuromoji IPADIC 0.9.0

`com.atilika.kuromoji:kuromoji-core:0.9.0` and `kuromoji-ipadic:0.9.0`, Apache-2.0.
The vendored `com.tcrrry.lyrics.dictionary.Tokenizer` retains the upstream header;
its resource resolver is adapted to SDK assets. Dictionary/resource licensing
and upstream notices are preserved verbatim in `assets/licenses/kuromoji-LICENSE.md`
and `assets/licenses/kuromoji-NOTICE.md`. Eight dictionary binaries are copied
from the pinned Maven artifact; individual hashes are in `docs/provenance.json`.

## XExcent AudioEnhancer USB Exclusive & NeriPlayer USB Native Transport

The integrated "USB 独占增强" (including Smart USB Exclusive) ports the USB exclusive
direct output engine, route authority, volume safety state machines, and dual-ABI
`libaudioenhancer_usb.so` native transport from
[XExcent/Audio-Enhancer-AM-Plus-Plus](https://github.com/XExcent/Audio-Enhancer-AM-Plus-Plus)
(`v1.7.9`, GPL-3.0) and upstream [cwuom/NeriPlayer](https://github.com/cwuom/NeriPlayer)
USB transport (GPL-3.0 / libusb LGPL-2.1). Upstream license texts are preserved in
`assets/licenses/NERIPLAYER-USB-GPL-3.0.txt`,
`assets/licenses/NERIPLAYER-USB-LIBUSB-LGPL-2.1.txt`, and
`assets/licenses/NERIPLAYER-USB-NATIVE-LICENSE.md`.

## Korean and Cantonese pronunciation

CLDR Korean transform (Unicode license), pinned commit
`5b159148f1390735049e296723f6b847229b23ef`, full license in
`assets/pronunciation/ko/LICENSE`.

Rime Cantonese dictionaries, pinned commit
`259f0e48bba840c3a2e0d117539e96937f3d89bc`, CC BY 4.0, full license in
`assets/pronunciation/yue/LICENSE-CC-BY`. Sources and hashes are recorded in
`assets/pronunciation-modules.json`.

## Kotlin, AndroidX, coroutines and JSON

Kotlin stdlib 2.4.10, kotlinx-coroutines 1.9.0,
kotlinx-serialization-json 1.6.3 and AndroidX RecyclerView 1.4.0 use Apache-2.0.
Dependency notices are retained in the compiler APK and plugin META-INF material.

Libxposed API 102.0.0 and DexKit 2.2.0 (Apache-2.0) are compile-only dependencies
for retained auxiliary source signatures; plugin hooks exclusively use the SDK.

## Optional ML Kit companion

`com.google.mlkit:translate:17.0.3` and its Google dependencies are confined to the
companion APK. Android library notices are packaged by Gradle. Models are downloaded
on user request using Google's ML Kit service; none are redistributed in this ZIP.

## AMLyricBlur

Adapted from `a23bc/amlyricblur`, commit
`3417e217d7692ae742bbae80d2bd51aadffcd59e`.

MIT License

Copyright (c) 2026 a23bc

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.

## AM++ native lyric result channel

`LyricsResultSubmissionBridge`, `LyricsResultSubmissionContract`, the member resolver
from `FragmentProfileMembers`, and opaque parser document tracking are adapted from
[Zennmn/AM-plus-plus](https://github.com/Zennmn/AM-plus-plus/tree/d781fc260198f26a61f3d8631a19527c6bf17594),
commit `d781fc260198f26a61f3d8631a19527c6bf17594`, GPL-3.0. Hooks use the plugin SDK,
with plugin lifecycle cleanup; only the exact 1609 result-channel profile is imported.
The plugin's pronunciation, translation and original-lyrics presentation remains its
existing implementation.

## Java-WebSocket and SLF4J (Listen Together)

`org.java-websocket:Java-WebSocket:1.6.0` and its transitive dependency `org.slf4j:slf4j-api`
are licensed under the MIT License for the integrated Listen Together feature. Their full
license notices are preserved in `assets/licenses/Java-WebSocket-LICENSE.txt` and
`assets/licenses/SLF4J-LICENSE.txt`.
