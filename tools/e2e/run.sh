#!/bin/bash
# Uruchamiane w GitHub Actions przy działającym emulatorze: serwery, instalacja, test.
set -e
cd "$(dirname "$0")/../.."
export OUT="$PWD/e2e-out"; mkdir -p "$OUT"
python3 tools/e2e/mock.py > "$OUT/mock.txt" 2>&1 &
MOCK=$!
trap 'kill $MOCK' EXIT
sleep 2
adb install -r -g app/build/outputs/apk/release/app-release.apk
bash tools/e2e/fake_apps.sh
adb logcat -c
set +e
python3 -u tools/e2e/$1.py 2>&1 | tee "$OUT/wynik.txt"
CODE=${PIPESTATUS[0]}
adb logcat -d > "$OUT/logcat.txt"
exit $CODE
