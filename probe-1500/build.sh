#!/usr/bin/env bash
# Builds both probe APKs with the SDK tools alone, into probe-1500/out.
set -euo pipefail
cd "$(dirname "$0")"
BT="$(find "$ANDROID_HOME/build-tools" -mindepth 1 -maxdepth 1 | sort -V | tail -1)"
JAR="$ANDROID_HOME/platforms/android-35/android.jar"
rm -rf out && mkdir out
keytool -genkeypair -keystore out/k.jks -storepass android -keypass android -alias k \
  -keyalg RSA -dname CN=probe -validity 30 2> /dev/null
for app in writer observer; do
  mkdir "out/$app"
  javac -nowarn --release 11 -cp "$JAR" -d "out/$app" "$app"/*.java
  mapfile -t classes < <(find "out/$app" -name '*.class')
  "$BT/d8" --min-api 30 --lib "$JAR" --output "out/$app" "${classes[@]}"
  "$BT/aapt2" link -I "$JAR" --manifest "$app/AndroidManifest.xml" -o "out/$app.apk"
  (cd "out/$app" && zip -q "../$app.apk" classes.dex)
  "$BT/zipalign" -f 4 "out/$app.apk" "out/$app-aligned.apk"
  "$BT/apksigner" sign --ks out/k.jks --ks-pass pass:android --out "out/$app.apk" "out/$app-aligned.apk"
done
ls -l out/*.apk
