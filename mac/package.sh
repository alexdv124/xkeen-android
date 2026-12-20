#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
export JAVA_HOME="${JAVA_HOME:-$PWD/../build-tools/jdk-17}"
export PATH="$JAVA_HOME/bin:$PATH"
if command -v gradle >/dev/null; then
    gradle_bin=gradle
else
    choices=("$HOME"/.gradle/wrapper/dists/gradle-8.11.1-bin/*/gradle-8.11.1/bin/gradle)
    gradle_bin=${choices[0]}
fi
unset XK_ROUTER_HOST
"$gradle_bin" --console=plain installDist test
mkdir -p build/XKeen.iconset build/package
swift Icon.swift
iconutil -c icns build/XKeen.iconset -o build/XKeen.icns
app=build/package/XKeen.app
rm -rf "$app"
jpackage --type app-image --name XKeen --app-version 1.11.14 --mac-package-identifier com.xkeen.mac \
    --dest build/package --input build/install/xkeen-mac/lib --main-jar xkeen-mac.jar \
    --main-class com.xkeen.mac.MainKt --icon build/XKeen.icns \
    --java-options "-Dfile.encoding=UTF-8" --java-options "-Xmx512m" \
    --add-modules java.se,jdk.crypto.ec,jdk.unsupported,jdk.localedata,jdk.charsets,jdk.unsupported.desktop \
    --jlink-options "--strip-debug --no-header-files --no-man-pages --compress=2"
codesign --force --deep --sign - "$app"
codesign --verify --deep --strict "$app"
ditto -c -k --norsrc --keepParent "$app" build/package/XKeen-1.11.14-Mac-ARM64.zip
