#!/usr/bin/env bash
set -Eeuo pipefail
stage=preflight
suffix=none
trap 'printf "STRICT_CLICK_BUILD stage=%s fixture=%s exit=%s\n" "$stage" "$suffix" "$?" >&2' ERR
mark() { stage="$1"; printf "STRICT_CLICK_BUILD stage=%s fixture=%s\n" "$stage" "$suffix"; }
# Disposable qualification APKs: no product signer, permission, account, or upload.
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
out="${1:?New fixture output directory}"
mkdir -m 700 "$out"
build_tools="$(find "$sdk/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)"
printf 'STRICT_CLICK_BUILD build_tools=%s\n' "$(basename "$build_tools")"
for tool in aapt2 zipalign apksigner d8; do test -x "$build_tools/$tool"; done
jar="$sdk/platforms/android-35/android.jar"
test -s "$jar"
mark key_generation
keytool -genkeypair -noprompt -alias fixture -keyalg RSA -keysize 2048 -validity 2 \
  -dname 'CN=Disposable StrictClick Fixture' -keystore "$out/ephemeral.jks" \
  -storepass fixtureonly -keypass fixtureonly >/dev/null
mark certificate_export
keytool -exportcert -alias fixture -keystore "$out/ephemeral.jks" -storepass fixtureonly -file "$out/ephemeral.der" >/dev/null
test -s "$out/ephemeral.der"
expected="$(sha256sum "$out/ephemeral.der" | cut -d ' ' -f 1)"
[[ "$expected" =~ ^[a-f0-9]{64}$ ]]
for suffix in alpha beta; do
  mark source_generation
  pkg="com.silentexec.fixture.strictclick.$suffix"
  dir="$out/$suffix"
  mkdir -p "$dir/res/values" "$dir/generated" "$dir/classes" "$dir/dex"
  cat > "$dir/res/values/ids.xml" <<'EOF'
<resources>
    <item name="focus_mode" type="id"/>
    <item name="compact_view" type="id"/>
    <item name="focus_changes" type="id"/>
    <item name="compact_changes" type="id"/>
</resources>
EOF
  cat > "$dir/AndroidManifest.xml" <<EOF
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="$pkg"
 android:versionCode="1" android:versionName="1">
 <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="31"/>
 <application android:label="Strict Click Fixture $suffix" android:allowBackup="false"
  android:usesCleartextTraffic="false">
  <activity android:name=".ToggleActivity" android:exported="true"
   android:screenOrientation="portrait">
   <intent-filter>
    <action android:name="android.intent.action.MAIN"/>
    <category android:name="android.intent.category.LAUNCHER"/>
   </intent-filter>
  </activity>
 </application>
</manifest>
EOF
  reversed=false
  if [[ "$suffix" == beta ]]; then reversed=true; fi
  cat > "$dir/ToggleActivity.java" <<EOF
package $pkg;
import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.TextView;
public class ToggleActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(24, 24, 24, 24);
        CheckBox focus = new CheckBox(this); focus.setId(R.id.focus_mode);
        focus.setText("Focus mode"); focus.setChecked(false);
        CheckBox compact = new CheckBox(this); compact.setId(R.id.compact_view);
        compact.setText("Compact view"); compact.setChecked(false);
        TextView focusCount = new TextView(this); focusCount.setId(R.id.focus_changes);
        TextView compactCount = new TextView(this); compactCount.setId(R.id.compact_changes);
        focusCount.setVisibility(View.INVISIBLE); compactCount.setVisibility(View.INVISIBLE);
        final int[] f = {0}; final int[] c = {0};
        focus.setOnClickListener(v -> { focusCount.setText("Changes: " + (++f[0])); focusCount.setVisibility(View.VISIBLE); });
        compact.setOnClickListener(v -> { compactCount.setText("Changes: " + (++c[0])); compactCount.setVisibility(View.VISIBLE); });
        if ($reversed) { root.addView(compact); root.addView(focus); }
        else { root.addView(focus); root.addView(compact); }
        // Oracle counters are invisible before the sole model inference.
        root.addView(focusCount); root.addView(compactCount);
        setContentView(root);
    }
}
EOF
  mark resource_compile
  "$build_tools/aapt2" compile --dir "$dir/res" -o "$dir/compiled.zip"
  mark resource_link
  "$build_tools/aapt2" link -I "$jar" --manifest "$dir/AndroidManifest.xml" \
    --java "$dir/generated" -o "$dir/unsigned.apk" "$dir/compiled.zip"
  mark java_compile
  javac -source 8 -target 8 -classpath "$jar" -d "$dir/classes" \
    "$dir/ToggleActivity.java" "$dir/generated/${pkg//./\/}/R.java"
  mark dex_compile
  find "$dir/classes" -type f -name '*.class' -print0 | xargs -0 "$build_tools/d8" \
    --lib "$jar" --min-api 26 --output "$dir/dex"
  test -s "$dir/dex/classes.dex"
  mark dex_insertion
  (cd "$dir/dex" && zip -q -j "../unsigned.apk" classes.dex)
  mark zip_alignment
  "$build_tools/zipalign" -p -f 4 "$dir/unsigned.apk" "$dir/aligned.apk"
  mark apk_sign
  "$build_tools/apksigner" sign --ks "$out/ephemeral.jks" --ks-key-alias fixture \
    --ks-pass pass:fixtureonly --key-pass pass:fixtureonly --out "$out/$suffix.apk" "$dir/aligned.apk"
  mark signed_apk_verification
  python3 "$(dirname "$0")/verify_strict_click_fixture_apk.py" "$build_tools" "$out/$suffix.apk" "$expected" "$pkg"
  mark verified_fixture
done

printf '%s\n' "$expected" > "$out/signer.sha256"
mark complete
