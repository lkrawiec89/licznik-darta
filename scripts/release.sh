#!/usr/bin/env bash
# Wydanie nowej wersji jednym poleceniem:
#   scripts/release.sh <versionName> "<tytuł wydania>" <plik-z-opisem-zmian.md>
# Przykład:
#   scripts/release.sh 1.1.28 "Wibracje i zamknięcia legów" notes.md
#
# Kroki: testy → podbicie wersji (versionCode +1) → build release →
# changelog fastlane → commit + push → GitHub Release (OTA) → Firebase App Distribution.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
REPO="lkrawiec89/licznik-darta"
FIREBASE_APP="1:238818295043:android:2d25cb14cbfd6f319dfd36"
FIREBASE_CREDS="/opt/firebase-service-account.json"
GRADLE_FILE="$ROOT/app/build.gradle.kts"

if [ $# -ne 3 ]; then
    sed -n 2,4p "$0" | sed 's/^# \{0,1\}//'
    exit 1
fi
NAME="$1"; TITLE="$2"; NOTES="$3"
[ -f "$NOTES" ] || { echo "Brak pliku z opisem zmian: $NOTES" >&2; exit 1; }

cd "$ROOT"
if [ -n "$(git status --porcelain --untracked-files=no)" ]; then
    echo "Masz niezacommitowane zmiany — najpierw je zacommituj." >&2
    git status --short --untracked-files=no >&2
    exit 1
fi
if gh release view "v$NAME" -R "$REPO" >/dev/null 2>&1; then
    echo "Wydanie v$NAME już istnieje na GitHubie." >&2
    exit 1
fi

OLD_CODE=$(sed -n 's/^ *versionCode = \([0-9]*\).*/\1/p' "$GRADLE_FILE")
CODE=$((OLD_CODE + 1))
echo "==> Wersja $NAME (build $CODE)"

echo "==> Testy"
./gradlew -q test

echo "==> Podbicie wersji"
sed -i "s/^\( *versionCode = \)[0-9]*/\1$CODE/; s/^\( *versionName = \)\"[^\"]*\"/\1\"$NAME\"/" "$GRADLE_FILE"

echo "==> Build release"
./gradlew -q assembleRelease -x lintVitalRelease -x lint
APK="$ROOT/LicznikDarta-$NAME.apk"
cp app/build/outputs/apk/release/app-release.apk "$APK"

echo "==> Changelog fastlane"
for loc in pl-PL en-US; do
    dir="fastlane/metadata/android/$loc/changelogs"
    [ -d "$dir" ] && cp "$NOTES" "$dir/$CODE.txt"
done

echo "==> Commit i push"
git add "$GRADLE_FILE" fastlane/metadata/android/*/changelogs/"$CODE".txt
git commit -q -m "release: v$NAME (build $CODE)"
git push -q origin HEAD

echo "==> GitHub Release (OTA czyta stąd versionCode)"
BODY="$(mktemp)"
trap 'rm -f "$BODY"' EXIT
{ echo "versionCode: $CODE"; echo; echo "### Licznik Darta v$NAME (build $CODE)"; echo; cat "$NOTES"; } > "$BODY"
gh release create "v$NAME" -R "$REPO" --target "$(git rev-parse HEAD)" \
    --title "v$NAME (build $CODE) - $TITLE" --notes-file "$BODY" "$APK"

echo "==> Firebase App Distribution"
GOOGLE_APPLICATION_CREDENTIALS="$FIREBASE_CREDS" firebase appdistribution:distribute "$APK" \
    --app "$FIREBASE_APP" --release-notes-file "$NOTES"

echo "==> Gotowe: https://github.com/$REPO/releases/tag/v$NAME"
