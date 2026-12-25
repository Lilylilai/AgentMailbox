#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
cache="${AGENT_MAILBOX_CACHE:-$HOME/.cache/agent-mailbox}"
export MAILBOX_CF_CACHE="${MAILBOX_CF_CACHE:-$cache/tunnel}"
src=app/src/main
base=$src/java/org/agentmailbox/app
out=app/build/release
rm -rf "$out"
mkdir -p "$out"/{classes,gen,kt,dex,assets/vendor/dist,sdk}
python3 tools/deps.py "$cache"
python3 tools/cloudflare/build.py
unzip -q "$cache/build.zip" -d "$out/sdk"
sdk=$out/sdk/android-37.0
unzip -p "$cache/platform.zip" android-37.0/android.jar > "$out/android.jar"
unzip -p "$cache/exif.aar" classes.jar > "$out/exif.jar"
assets=$out/assets
cp ui-spike-editor/{index.html,style.css,app.js,draft.js,registry.js,materials.js,editor.js,images.js,catalog.js,raster.js,admin.js,host.js} "$assets"
tar xOzf "$cache/fab.tgz" package/dist/index.min.js > "$assets/vendor/dist/index.min.js"
tar xOzf "$cache/fab.tgz" package/LICENSE | cmp - licenses/fabric.txt
python3 tools/art.py "$assets"
cp app/build/cloudflare/assets/cloudflared-{notices.txt,sbom.json} "$assets"
mkdir "$assets/licenses"
cp LICENSE NOTICE licenses/*.txt "$assets/licenses/"
unzip -p "$cache/exif.aar" META-INF/androidx/exifinterface/exifinterface/LICENSE.txt > "$assets/licenses/exif.txt"
sed -e 's/<application$/<application android:extractNativeLibs="true"/' -e 's/android:name="\./android:name="org.agentmailbox.app./g' -e 's/<manifest /<manifest package="org.agentmailbox.app" /' -e 's/${applicationId}/org.agentmailbox.app/' "$src/AndroidManifest.xml" > "$out/AndroidManifest.xml"
"$sdk/aapt2" compile --dir "$src/res" -o "$out/res.zip"
"$sdk/aapt2" link --manifest "$out/AndroidManifest.xml" -I "$out/android.jar" --min-sdk-version 26 --target-sdk-version 37 --version-code 1 --version-name 1.0.0-rc.1 --java "$out/gen" -A "$assets" -o "$out/base.apk" "$out/res.zip"
java -m jdk.compiler/com.sun.tools.javac.Main -source 17 -target 17 -encoding UTF-8 -d "$out/classes" "$base"/core/*.java "$out/gen/org/agentmailbox/app/R.java"
compiler=$(printf '%s:' "$cache"/{kotlin-compiler-embeddable,kotlin-stdlib,kotlin-script-runtime,kotlin-daemon-embeddable,reflect,coroutines,annotations}.jar)
java -Xmx1500m -cp "${compiler%:}" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 17 -classpath "$out/android.jar:$out/exif.jar:$cache/stdlib.jar:$cache/annotation.jar:$out/classes" -d "$out/kt" "$base"/*.kt "$base"/c2/*.kt
python3 - "$out" <<'PY'
import sys,zipfile,pathlib
p=pathlib.Path(sys.argv[1])
with zipfile.ZipFile(p/'compiled.jar','w',8) as z:
    for root in [p/'classes',p/'kt']:
        for f in sorted(root.rglob('*.class')):
            z.write(f,f.relative_to(root))
PY
"$sdk/d8" --lib "$out/android.jar" --min-api 26 --output "$out/dex" "$out/compiled.jar" "$out/exif.jar" "$cache"/{stdlib,annotation,annotations,jspecify}.jar
python3 - "$out" <<'PY'
import sys,zipfile,pathlib
p=pathlib.Path(sys.argv[1])
with zipfile.ZipFile(p/'base.apk','a') as z:
    lib='arm64-v8a/libcloudflared.so'
    for f in sorted((p/'dex').glob('*.dex')):
        z.writestr(zipfile.ZipInfo(f.name),f.read_bytes(),8)
    z.writestr(zipfile.ZipInfo('lib/'+lib),(p.parent/'cloudflare/jni'/lib).read_bytes(),8)
PY
"$sdk/zipalign" -f -p 4 "$out/base.apk" "$out/unsigned.apk"
echo "$out/unsigned.apk"
