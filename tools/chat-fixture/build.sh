#!/usr/bin/env bash
# Build a local-only, debug-signed chat fixture. Does not install it.
set -euo pipefail
cd "$(dirname "$0")"
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-"$HOME/Library/Android/sdk"}}
export PATH="$sdk/build-tools/36.0.0:$PATH"
platform=${ANDROID_JAR:-"$sdk/platforms/android-36/android.jar"}
if [[ ! -f "$platform" ]]; then
    echo 'Set ANDROID_JAR to the android.jar of an installed SDK platform (API 34+).' >&2
    exit 1
fi
mkdir -p ../../build/chat-fixture
out=$(cd ../../build/chat-fixture && pwd)
work=$(mktemp -d "$out/Chat.XXXXXXXX")
mkdir "$work/classes" "$work/dex"
cat > "$work/AndroidManifest.xml" <<'EOF'
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="dev.androidfly.chatfixture"
    android:versionCode="1" android:versionName="1.0">
  <uses-sdk android:minSdkVersion="34" android:targetSdkVersion="36"/>
  <application android:label="Test Chat" android:allowBackup="false"
      android:theme="@android:style/Theme.Material.Light.NoActionBar">
    <activity android:name=".Chat" android:windowSoftInputMode="adjustResize"
        android:launchMode="singleTask" android:exported="true">
      <intent-filter>
        <action android:name="android.intent.action.MAIN"/>
        <category android:name="android.intent.category.LAUNCHER"/>
      </intent-filter>
    </activity>
  </application>
</manifest>
EOF
javac --release 17 -classpath "$platform" -d "$work/classes" Chat.java
d8 --lib "$platform" --min-api 34 --output "$work/dex" "$work/classes/dev/androidfly/chatfixture/"*.class
aapt2 link -o "$work/app.apk" -I "$platform" --manifest "$work/AndroidManifest.xml"
(cd "$work/dex" && zip -q "$work/app.apk" classes.dex)
zipalign -p 4 "$work/app.apk" "$work/aligned.apk"
apksigner sign --ks "$HOME/.android/debug.keystore" --ks-pass pass:android \
    --out "$out/Chat.apk" "$work/aligned.apk"
apksigner verify "$out/Chat.apk"
echo "$out/Chat.apk"
