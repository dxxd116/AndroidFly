#!/usr/bin/env bash
# Build two standalone, debug-signed test apps. No installation or device settings.
set -euo pipefail
cd "$(dirname "$0")"
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-"$HOME/Library/Android/sdk"}}
export PATH="$sdk/build-tools/36.0.0:$PATH"
platform=${ANDROID_JAR:-"$sdk/platforms/android-36/android.jar"}
if [[ ! -f "$platform" ]]; then
    echo 'Set ANDROID_JAR to the android.jar of an installed SDK platform (API 34+).' >&2
    exit 1
fi
mkdir -p ../../build/keyboard-fixtures
out=$(cd ../../build/keyboard-fixtures && pwd)
for name in Browser Secondary; do
    if [[ $name == Browser ]]; then
        package=dev.androidfly.keyboardfixture
        permission='<uses-permission android:name="android.permission.INTERNET"/>'
        soft_input=adjustResize
        # Live launches the browser again after the test has staged its content.
        # Reuse that activity even if the earlier launch came from an adb component intent.
        launch_mode=singleTask
        cleartext=true
    else
        package=dev.androidfly.focusfixture
        permission=''
        soft_input=stateUnchanged
        launch_mode=standard
        cleartext=false
    fi
    work=$(mktemp -d "$out/$name.XXXXXXXX")
    mkdir "$work/classes" "$work/dex"
    cat > "$work/AndroidManifest.xml" <<EOF
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="$package" android:versionCode="1">
  <uses-sdk android:minSdkVersion="34" android:targetSdkVersion="36"/>
  $permission
  <application android:label="Test $name" android:allowBackup="false" android:usesCleartextTraffic="$cleartext"
      android:theme="@android:style/Theme.Material.Light.NoActionBar">
    <activity android:name=".$name" android:windowSoftInputMode="$soft_input" android:launchMode="$launch_mode" android:exported="true">
      <intent-filter>
        <action android:name="android.intent.action.MAIN"/>
        <category android:name="android.intent.category.LAUNCHER"/>
      </intent-filter>
    </activity>
  </application>
</manifest>
EOF
    javac --release 17 -classpath "$platform" -d "$work/classes" "$name.java"
    d8 --lib "$platform" --min-api 34 --output "$work/dex" "$work/classes/${package//.//}"/*.class
    aapt2 link -o "$work/app.apk" -I "$platform" --manifest "$work/AndroidManifest.xml"
    (cd "$work/dex" && zip -q "$work/app.apk" classes.dex)
    zipalign -p 4 "$work/app.apk" "$work/aligned.apk"
    apksigner sign --ks "$HOME/.android/debug.keystore" --ks-pass pass:android \
        --out "$out/$name.apk" "$work/aligned.apk"
    apksigner verify "$out/$name.apk"
    echo "$out/$name.apk"
done
