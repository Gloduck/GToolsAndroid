#!/usr/bin/env bash
set -euo pipefail
usage() {
  cat <<'EOF'
Usage: bash build_apk.sh [--test] [--debug]
  Build a signed GTools Editor APK using Docker (Linux amd64).
  --test   Run compatibility tests against ../GTools/frontend before packaging
  --debug  Build a separate debuggable package with an ephemeral signing key for emulators
  -h, --help  Show this help
EOF
}
test_mode=false
debug=false
for arg in "$@"; do
  case "$arg" in
    --test) test_mode=true ;;
    --debug) debug=true ;;
    -h|--help) usage; exit 0 ;;
    *) usage >&2; exit 2 ;;
  esac
done
cd "$(dirname "${BASH_SOURCE[0]}")"
export MSYS_NO_PATHCONV=1
image=gtools-editor-builder:36
docker build -q -t "$image" .
mounts=(-v "$PWD:/project/GToolsAndroid:ro" -w /project/GToolsAndroid)
if "$test_mode"; then
  # 测试只读挂载源码，不挂载签名卷。通配符交给容器里的 Bash 展开。
  docker run --rm --network none "${mounts[@]}" \
    --mount "type=bind,src=$PWD/../GTools/frontend/src,dst=/project/GTools/frontend/src,readonly" \
    --mount "type=bind,src=$PWD/../GTools/frontend/package.json,dst=/project/GTools/frontend/package.json,readonly" \
    "$image" bash -ec '
    export LC_ALL=C.UTF-8
    javac --release 8 -encoding UTF-8 -d /tmp \
      src/cn/mxecy/gtools/EditorAddress.java tests/EditorAddressTest.java \
      src/cn/mxecy/gtools/BrowserCookies.java tests/BrowserCookiesTest.java \
      src/cn/mxecy/gtools/ScriptFiles.java tests/ScriptFilesTest.java \
      src/cn/mxecy/gtools/UserScript.java tests/UserScriptTest.java \
      src/cn/mxecy/gtools/WorkingDirectories.java tests/WorkingDirectoriesTest.java
    java -cp /tmp cn.mxecy.gtools.EditorAddressTest
    java -cp /tmp cn.mxecy.gtools.WorkingDirectoriesTest
    java -cp /tmp cn.mxecy.gtools.BrowserCookiesTest
    java -cp /tmp cn.mxecy.gtools.ScriptFilesTest
    java -cp /tmp cn.mxecy.gtools.UserScriptTest
    echo "Editor address, working directory, cookie and userscript tests passed"
    node --test tests/*.test.mjs'
fi
mkdir -p out
key_mount=(--mount type=volume,source=gtools-editor-signing,target=/signing)
if "$debug"; then key_mount=(--tmpfs /signing); fi
docker run --rm -i --network none "${mounts[@]}" "${key_mount[@]}" \
  -v "$PWD/out:/output" -e "OWNER=$(id -u):$(id -g)" -e "DEBUG_BUILD=$debug" \
  "$image" bash -es <<'BUILD'
set -uo pipefail
sdk=/opt/sdk
work=$(mktemp -d)
mkdir "$work/classes" "$work/dex"
manifest="$work/AndroidManifest.xml"
name=GTools-Editor
cp AndroidManifest.xml "$manifest"
if "$DEBUG_BUILD"; then
  name=GTools-Editor-debug
  sed -i 's/<application /<application android:debuggable="true" /;s/package="cn.mxecy.gtools"/package="cn.mxecy.gtools.dev"/' "$manifest"
fi
aapt2 compile --dir res -o "$work/res.zip"
aapt2 link -I "$sdk/android.jar" --manifest "$manifest" -A assets --java "$work/generated" \
    --custom-package cn.mxecy.gtools -o "$work/app.apk" "$work/res.zip"
javac -J-Xmx256m -encoding UTF-8 --release 8 -cp "$sdk/android.jar:$sdk/webkit.jar" \
    -d "$work/classes" "$work/generated/cn/mxecy/gtools/R.java" src/cn/mxecy/gtools/*.java src/dev/executor/core/ShellRuntime.java
jar cf "$work/app.jar" -C "$work/classes" .
java -Xmx384m -cp "$sdk/android-16/lib/d8.jar" com.android.tools.r8.R8 \
    --release --min-api 28 --lib "$sdk/android.jar" --output "$work/dex" \
    --pg-conf "$sdk/webkit.pro" --pg-conf rules.pro "$work/app.jar" "$sdk/webkit.jar"
zip -jq "$work/app.apk" "$work/dex/classes.dex"
zipalign -f 4 "$work/app.apk" "$work/aligned.apk"
# 签名材料只在 Docker 卷内生成和使用，不进入源码和输出目录。
umask 077
if [[ ! -e /signing/editor.p12 ]]; then
  head -c 36 /dev/urandom | base64 > /signing/password
  keytool -genkeypair -keystore /signing/editor.p12 -storetype PKCS12 -storepass:file /signing/password \
    -alias editor -keyalg RSA -keysize 3072 -validity 10950 -dname "CN=GTools Editor"
fi
apksigner sign --ks /signing/editor.p12 --ks-pass file:/signing/password \
    --v4-signing-enabled false --out "$work/$name.apk" "$work/aligned.apk"
apksigner verify -v --print-certs "$work/$name.apk"
zipalign -c 4 "$work/$name.apk"
aapt dump badging "$work/$name.apk" | sed -n '1,7p'
cd "$work"
sha256sum "$name.apk" | tee "$name.apk.sha256"
zip -q "$name-APK.zip" "$name.apk"
install -m 644 -o "${OWNER%:*}" -g "${OWNER#*:}" "$name.apk" "$name.apk.sha256" "$name-APK.zip" /output/
BUILD
