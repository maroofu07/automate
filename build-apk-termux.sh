#!/data/data/com.termux/files/usr/bin/bash
# Build a signed Release APK on Android using Termux with your ONE persistent release keystore.
# Never generate a throwaway keystore per build; create one persistent keystore once (see README.md).
set -e
pkg update -y
pkg install openjdk-17 gradle git -y

if [ ! -f keystore.properties ] && { [ -z "$RELEASE_KEYSTORE_PATH" ] || [ -z "$RELEASE_KEYSTORE_PASSWORD" ] || [ -z "$RELEASE_KEY_ALIAS" ] || [ -z "$RELEASE_KEY_PASSWORD" ]; }; then
  echo "ERROR: Release signing credentials not configured."
  echo "Create a local keystore.properties (gitignored) or export RELEASE_KEYSTORE_PATH, RELEASE_KEYSTORE_PASSWORD, RELEASE_KEY_ALIAS, and RELEASE_KEY_PASSWORD."
  echo "See README.md for one-time keystore creation instructions. (For unsigned debug builds, run: ./gradlew assembleDebug)"
  exit 1
fi

chmod +x ./gradlew
./gradlew assembleRelease
echo "Release APK compiled successfully! File located at:"
ls -lh app/build/outputs/apk/release/*.apk
