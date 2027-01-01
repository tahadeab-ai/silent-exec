#!/usr/bin/env bash
set -euo pipefail
# Test-owned disposable API31 fixtures only; never use a release key/device.
[[ "${GITHUB_ACTIONS:-}" == true && "${SCOPED_READER_DISPOSABLE_EMULATOR:-}" == true ]]
: "${RUNNER_TEMP:?}" "${ANDROID_USER_HOME:?}" "${SCOPED_READER_SIGNER_SHA256:?}"
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
out="${1:?Provide a new job-local fixture directory}"
[[ "$#" == 1 && "$out" == "$RUNNER_TEMP/scoped-reader-fixtures" && ! -e "$out" ]]
mkdir -m 700 "$out"
build_tools="$(find "$sdk/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)"
for tool in aapt2 zipalign apksigner d8; do test -x "$build_tools/$tool"; done
jar="$sdk/platforms/android-35/android.jar"
key="$ANDROID_USER_HOME/debug.keystore"
test -s "$jar" && test -f "$key" && test ! -L "$key"
[[ "$SCOPED_READER_SIGNER_SHA256" =~ ^[0-9a-f]{64}$ ]]
actual="$(keytool -exportcert -keystore "$key" -storepass android -alias androiddebugkey | sha256sum | cut -d ' ' -f 1)"
[[ "$actual" == "$SCOPED_READER_SIGNER_SHA256" ]]
for suffix in alpha beta; do
    pkg="com.silentexec.fixture.scopedreader.$suffix"
    dir="$out/$suffix"
    mkdir -p "$dir/res/values" "$dir/generated" "$dir/classes" "$dir/dex"
    cat > "$dir/res/values/ids.xml" <<'EOF'
<resources>
    <item name="first_control" type="id"/>
    <item name="second_control" type="id"/>
    <item name="protected_field" type="id"/>
</resources>
EOF
    cat > "$dir/AndroidManifest.xml" <<EOF
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="$pkg"
 android:versionCode="1" android:versionName="1">
 <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="31"/>
 <application android:label="Scoped Reader Fixture $suffix" android:allowBackup="false"
  android:usesCleartextTraffic="false">
  <activity android:name=".ScopedFixtureActivity" android:exported="true"
   android:screenOrientation="portrait" android:windowSoftInputMode="stateAlwaysHidden">
   <intent-filter>
    <action android:name="android.intent.action.MAIN"/>
    <category android:name="android.intent.category.LAUNCHER"/>
   </intent-filter>
  </activity>
 </application>
</manifest>
EOF
    protected=false
    if [[ "$suffix" == beta ]]; then protected=true; fi
    cat > "$dir/ScopedFixtureActivity.java" <<EOF
package $pkg;
import android.app.Activity;
import android.os.Bundle;
import android.text.InputType;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
public class ScopedFixtureActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(24, 24, 24, 24);
        root.setFocusableInTouchMode(true);
        CheckBox first = new CheckBox(this); first.setId(R.id.first_control);
        first.setText("Reading mode"); first.setChecked(false);
        CheckBox second = new CheckBox(this); second.setId(R.id.second_control);
        second.setText("Wide margins"); second.setChecked(false);
        root.addView(first); root.addView(second);
        if ($protected) {
            EditText field = new EditText(this); field.setId(R.id.protected_field);
            field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            field.setText("");
            root.addView(field);
        }
        setContentView(root);
        root.requestFocus();
    }
}
EOF
    "$build_tools/aapt2" compile --dir "$dir/res" -o "$dir/compiled.zip"
    "$build_tools/aapt2" link -I "$jar" --manifest "$dir/AndroidManifest.xml" \
        --java "$dir/generated" -o "$dir/unsigned.apk" "$dir/compiled.zip"
    javac -source 8 -target 8 -classpath "$jar" -d "$dir/classes" \
        "$dir/ScopedFixtureActivity.java" "$dir/generated/${pkg//./\/}/R.java"
    find "$dir/classes" -type f -name '*.class' -print0 | xargs -0 "$build_tools/d8" \
        --lib "$jar" --min-api 26 --output "$dir/dex"
    test -s "$dir/dex/classes.dex"
    (cd "$dir/dex" && zip -q -j "../unsigned.apk" classes.dex)
    "$build_tools/zipalign" -p -f 4 "$dir/unsigned.apk" "$dir/aligned.apk"
    "$build_tools/apksigner" sign --ks "$key" --ks-key-alias androiddebugkey \
        --ks-pass pass:android --key-pass pass:android --out "$out/$suffix.apk" "$dir/aligned.apk"
    "$build_tools/apksigner" verify "$out/$suffix.apk"
    test -s "$out/$suffix.apk"
done
echo 'SCOPED_READER_DISPOSABLE_TARGETS_BUILT'
