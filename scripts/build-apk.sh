#!/usr/bin/env bash
# Construit l'APK release signé de dentsu-qr et le publie dans public/ + releases/.
#   bash scripts/build-apk.sh
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]:-$0}")/.." && pwd)"
TOOLS="${ANDROID_TOOLCHAIN:-$HOME/.cache/android-tools}"
if [ ! -x "$TOOLS/jdk/bin/java" ] || [ ! -d "$TOOLS/android-sdk/platforms/android-34" ]; then
  bash /home/ubuntu/project/scripts/install-android-toolchain.sh
fi
export JAVA_HOME="$TOOLS/jdk"
export ANDROID_HOME="$TOOLS/android-sdk"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$HOME/.cache/gradle-home}"
export PATH="$JAVA_HOME/bin:$PATH"

cd "$ROOT"
echo "== copie des fichiers web dans Android"
npx cap sync android 2>&1 | tail -3
echo "== compilation Gradle (assembleRelease)"
(cd android && ./gradlew assembleRelease --no-daemon --console=plain)
APK="android/app/build/outputs/apk/release/app-release.apk"
[ -f "$APK" ] || { echo "APK introuvable : $APK" >&2; exit 1; }
mkdir -p releases public
cp "$APK" releases/dentsu-qr.apk
bash "$ROOT/scripts/sync-public.sh"
"$TOOLS/android-sdk/build-tools/34.0.0/apksigner" verify --print-certs releases/dentsu-qr.apk | head -3
ls -lh releases/dentsu-qr.apk
echo "APK-OK"
