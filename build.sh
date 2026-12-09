#!/bin/bash
# Полная сборка PDF Читатель 1.0.0 из исходников (без Gradle, как SmetaPRO).
# Пароль keystore НЕ хранится здесь: он лежит в файле .ks-pass рядом
# (chmod 600) и читается только в рантайме; в логах — только pass:***.
set -e
export JAVA_HOME="$HOME/workspace/tools/jdk-17.0.21.0.2+1"
export PATH="$JAVA_HOME/bin:$PATH"
SDK="$HOME/workspace/tools/android-sdk"
AAPT2="$SDK/build-tools/34.0.0/aapt2"
ANDROID_JAR="$SDK/platforms/android-34/android.jar"
D8="$SDK/build-tools/34.0.0/d8"
ZIPALIGN="$SDK/build-tools/34.0.0/zipalign"
APKSIGNER="$SDK/build-tools/34.0.0/apksigner"
DIR="$HOME/workspace/pdfreader-build-1.0.0/pdfreader"
BUILD="$HOME/workspace/pdfreader-build-1.0.0/work"
OUT="$HOME/workspace/your_files/PDFReader-v1.8.0.apk"
KS="$HOME/workspace/pdfreader-build-1.0.0/pdfreader.keystore"
KS_PASS=$(cat "$HOME/workspace/pdfreader-build-1.0.0/.ks-pass")
rm -rf "$BUILD"
mkdir -p "$BUILD/compiled" "$BUILD/gen" "$BUILD/classes" "$BUILD/dex"
"$AAPT2" compile --dir "$DIR/res" -o "$BUILD/compiled.zip"
mkdir -p "$BUILD/compiled" && cd "$BUILD/compiled" && unzip -q -o ../compiled.zip && cd "$DIR"
"$AAPT2" link -o "$BUILD/base.apk" -I "$ANDROID_JAR" --manifest "$DIR/AndroidManifest.xml" --java "$BUILD/gen" "$BUILD/compiled.zip"
find "$BUILD/gen" -name "*.java" > "$BUILD/sources.txt"
find "$DIR/src" -name "*.java" >> "$BUILD/sources.txt"
"$JAVA_HOME/bin/javac" -encoding UTF-8 -source 8 -target 8 -nowarn -cp "$ANDROID_JAR" -d "$BUILD/classes" @"$BUILD/sources.txt"
"$D8" --lib "$ANDROID_JAR" --output "$BUILD/dex" $(find "$BUILD/classes" -name "*.class")
cp "$BUILD/base.apk" "$BUILD/app-unsigned.apk"
cd "$BUILD/dex" && zip -q -r ../app-unsigned.apk classes.dex && cd "$DIR"
# assets — без сжатия (-0): AssetManager надёжно читает большие файлы
# PDF.js (worker 2,2 МБ) на всех версиях Android, zipalign их выравнивает.
cd "$DIR" && zip -q -0 -r "$BUILD/app-unsigned.apk" assets && cd "$DIR"
"$ZIPALIGN" -f 4 "$BUILD/app-unsigned.apk" "$BUILD/app-aligned.apk"
"$APKSIGNER" sign --ks "$KS" --ks-key-alias pdfreader --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" --out "$OUT" "$BUILD/app-aligned.apk"
"$APKSIGNER" verify --verbose --print-certs "$OUT"
"$AAPT2" dump badging "$OUT" | head -3
ls -lh "$OUT"
sha256sum "$OUT"
echo "BUILD OK"
