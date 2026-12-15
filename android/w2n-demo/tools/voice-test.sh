#!/bin/sh
# Builds tools/VoiceTest.kt with the app's Voices.kt and checks enrollment against Python reference embeddings.
# Same jars as engine-test.sh.
#   com.microsoft.onnxruntime:onnxruntime:1.32.0, org.json:json:20250517 (from Maven Central).
# usage: DEPS=<jar dir> tools/voice-test.sh <model dir> <wav> [<ref .bin>] ...
set -e
here="$(cd "$(dirname "$0")/.." && pwd)"
C="$HOME/.gradle/caches/modules-2/files-2.1"
jar() { cygpath -m "$(find "$C/$1" -name "$2" ! -name "*sources*" | head -1)"; }
JAVA="${JAVA_HOME:-C:/Program Files/Eclipse Adoptium/jdk-17.0.21.10002-hotspot}/bin/java"
K=2.4.10
STD=$(jar org.jetbrains.kotlin/kotlin-stdlib/$K "kotlin-stdlib-$K.jar")
CP="$(jar org.jetbrains.kotlin/kotlin-compiler-embeddable/$K '*.jar');$STD"
CP="$CP;$(jar org.jetbrains.kotlin/kotlin-script-runtime/$K '*.jar');$(jar org.jetbrains.kotlin/kotlin-reflect/2.0.21 '*.jar')"
CP="$CP;$(jar org.jetbrains.kotlin/kotlin-daemon-embeddable/$K '*.jar');$(jar org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm/1.9.0 '*.jar')"
CP="$CP;$(jar org.jetbrains/annotations/13.0 '*.jar')"
DEPS="$(cygpath -m "${DEPS:?set DEPS to the jar folder}")"
LIBS="$DEPS/onnxruntime-1.32.0.jar;$DEPS/json-20250517.jar"
out="$(cygpath -m "$here")/build/voice-test"
mkdir -p "$out"
src="$(cygpath -m "$here")/src/com/w2n/demo/Voices.kt"
"$JAVA" -cp "$CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -cp "$STD;$LIBS" \
  -d "$out/voice-test.jar" "$src" "$(cygpath -m "$here")/tools/VoiceTest.kt" 2>&1 | grep -v "^warning:" || true
"$JAVA" -cp "$out/voice-test.jar;$STD;$LIBS" com.w2n.demo.VoiceTestKt "$@"
