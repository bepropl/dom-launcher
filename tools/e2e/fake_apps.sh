#!/bin/bash
# Puste aplikacje o nazwach serwisów (bez kodu) – żeby Dom miał co „otworzyć” na emulatorze.
set -e
BT=$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)
JAR=$(ls "$ANDROID_HOME"/platforms/*/android.jar | sort -V | tail -1)
D=$(mktemp -d)
keytool -genkeypair -keystore "$D/k.jks" -storepass android -keypass android -alias t -keyalg RSA -validity 3650 -dname CN=test 2>/dev/null
app() { # pakiet, nazwa, schemat linków
  cat > "$D/AndroidManifest.xml" <<X
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="$1" android:versionCode="1">
  <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="34"/>
  <application android:label="$2" android:hasCode="false">
    <activity android:name="android.app.Activity" android:exported="true">
      <intent-filter><action android:name="android.intent.action.MAIN"/><category android:name="android.intent.category.LEANBACK_LAUNCHER"/></intent-filter>
      <intent-filter><action android:name="android.intent.action.VIEW"/><category android:name="android.intent.category.DEFAULT"/><data android:scheme="$3"/></intent-filter>
    </activity>
  </application>
</manifest>
X
  "$BT/aapt2" link -I "$JAR" --manifest "$D/AndroidManifest.xml" -o "$D/$1.raw.apk"
  "$BT/zipalign" -f 4 "$D/$1.raw.apk" "$D/$1.apk"
  "$BT/apksigner" sign --ks "$D/k.jks" --ks-pass pass:android "$D/$1.apk"
  adb install -r "$D/$1.apk"
}
app tv.emby.embyatv Emby embyatv
app test.disney Disney+ disneytest
