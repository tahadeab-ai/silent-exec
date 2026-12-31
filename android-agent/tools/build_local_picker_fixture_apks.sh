#!/usr/bin/env bash
set -euo pipefail
# GitHub Actions disposable emulator fixture artifacts only, never a production APK.
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
out="${1:?Provide a new fixture output directory}"
mkdir -m 700 "$out"
build_tools="$(find "$sdk/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)"
for tool in aapt2 zipalign apksigner; do test -x "$build_tools/$tool"; done
test -s "$sdk/platforms/android-35/android.jar"
keytool -genkeypair -noprompt -alias fixture -keyalg RSA -keysize 2048 -validity 2 \
    -dname 'CN=Disposable SilentExec Picker Fixture' -keystore "$out/ephemeral.jks" \
    -storepass fixtureonly -keypass fixtureonly >/dev/null
for suffix in alpha beta; do
    pkg="com.silentexec.fixture.picker.$suffix"
    cat > "$out/$suffix.xml" <<EOF
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="$pkg"
  android:versionCode="1" android:versionName="1">
  <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="35" />
  <application android:label="SilentExec Picker Fixture 742" android:hasCode="false"
    android:allowBackup="false">
    <activity android:name="android.app.Activity" android:exported="true">
      <intent-filter>
        <action android:name="android.intent.action.MAIN" />
        <category android:name="android.intent.category.LAUNCHER" />
      </intent-filter>
    </activity>
  </application>
</manifest>
EOF
    "$build_tools/aapt2" link -I "$sdk/platforms/android-35/android.jar" \
        --manifest "$out/$suffix.xml" -o "$out/$suffix-unsigned.apk"
    "$build_tools/zipalign" -p -f 4 "$out/$suffix-unsigned.apk" "$out/$suffix-aligned.apk"
    "$build_tools/apksigner" sign --ks "$out/ephemeral.jks" --ks-key-alias fixture \
        --ks-pass pass:fixtureonly --key-pass pass:fixtureonly --out "$out/$suffix.apk" \
        "$out/$suffix-aligned.apk"
    "$build_tools/apksigner" verify "$out/$suffix.apk"
done
