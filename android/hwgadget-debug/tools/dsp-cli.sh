#!/bin/sh
# Builds tools/DspCli.kt with the app's Dsp.kt into build/dsp-cli/dsp-cli.jar (the Kotlin compiler from Gradle's
# cache: no install needed), then runs it with the arguments given: dsp-cli.sh --selftest | in.wav out.wav [settings]
set -e
here="$(cd "$(dirname "$0")/.." && pwd)"
C="$HOME/.gradle/caches/modules-2/files-2.1"
jar() { cygpath -m "$(find "$C/$1" -name "$2" ! -name "*sources*" | head -1)"; }
JAVA="${JAVA_HOME:-C:/Program Files/Eclipse Adoptium/jdk-17.0.21.9-hotspot}/bin/java"
STD=$(jar org.jetbrains.kotlin/kotlin-stdlib/2.1.21 "kotlin-stdlib-2.1.21.jar")
CP="$(jar org.jetbrains.kotlin/kotlin-compiler-embeddable/2.1.21 '*.jar');$STD"
CP="$CP;$(jar org.jetbrains.kotlin/kotlin-script-runtime/2.1.21 '*.jar');$(jar org.jetbrains.kotlin/kotlin-reflect/2.0.21 '*.jar')"
CP="$CP;$(jar org.jetbrains.kotlin/kotlin-daemon-embeddable/2.1.21 '*.jar');$(jar org.jetbrains.intellij.deps/trove4j '*.jar')"
CP="$CP;$(jar org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm/1.10.2 '*.jar');$(jar org.jetbrains/annotations/13.0 '*.jar')"
out="$(cygpath -m "$here")/build/dsp-cli"
mkdir -p "$out"
src="$(cygpath -m "$here")/src/com/hwgadget/debug/Dsp.kt"
if [ ! -f "$out/dsp-cli.jar" ] || [ "$src" -nt "$out/dsp-cli.jar" ] || [ "$(dirname "$src")/Cer.kt" -nt "$out/dsp-cli.jar" ] || [ "$(cygpath -m "$here")/tools/DspCli.kt" -nt "$out/dsp-cli.jar" ]; then
  "$JAVA" -cp "$CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -cp "$STD" \
    -d "$out/dsp-cli.jar" "$src" "$(dirname "$src")/Cer.kt" "$(cygpath -m "$here")/tools/DspCli.kt" 2>&1 | grep -v "^warning: unable to find kotlin-stdlib" || true
fi
"$JAVA" -cp "$out/dsp-cli.jar;$STD" DspCliKt "$@"
