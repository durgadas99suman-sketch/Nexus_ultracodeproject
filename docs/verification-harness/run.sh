#!/bin/bash
# Usage: run.sh <project_root> <out_dir> <test .kt files...> -- <junit test classes...>
#
# Required environment (see README.md):
#   KOTLINC_HOME  unzipped kotlin-compiler-2.4.21 directory (contains bin/kotlinc and lib/)
#   ANDROID_JAR   android.jar of API 36 (compile-only stub jar is fine, e.g. $ANDROID_HOME/platforms/android-36/android.jar)
#   JUNIT_JAR     junit-4.13.2.jar        HAMCREST_JAR  hamcrest-2.2.jar (or hamcrest-core-1.3.jar)
# Compiles the project's non-UI Kotlin sources against REAL android.jar (API 36), REAL kotlinx-coroutines and
# harness stubs (okhttp3/okio/moshi/room/NotificationCompat), then compiles + runs JUnit 4 tests.
set -u
ROOT="$1"; OUT="$2"; shift 2
TESTS=(); while [ $# -gt 0 ] && [ "$1" != "--" ]; do TESTS+=("$1"); shift; done
[ "${1:-}" = "--" ] && shift
CLASSES=("$@")

: "${KOTLINC_HOME:?set KOTLINC_HOME}" "${ANDROID_JAR:?set ANDROID_JAR}" "${JUNIT_JAR:?set JUNIT_JAR}" "${HAMCREST_JAR:?set HAMCREST_JAR}"
H="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
T="$KOTLINC_HOME"
KC="$KOTLINC_HOME/bin/kotlinc"
JUNIT="$JUNIT_JAR"
HAM="$HAMCREST_JAR"
CP="$ANDROID_JAR:$KOTLINC_HOME/lib/kotlinx-coroutines-core-jvm.jar:$JUNIT:$HAM"
SRC="$ROOT/app/src/main/java/com/example"

rm -rf "$OUT"; mkdir -p "$OUT/gen" "$OUT/main" "$OUT/test"

# --- generated stubs for things only Gradle/AGP can really produce (R, UI entry points) ---
python3 - "$ROOT" "$OUT/gen" <<'PY'
import sys,re,os
root,gen=sys.argv[1],sys.argv[2]
res=os.path.join(root,'app/src/main/res')
strings=set(re.findall(r'<string name="([^"]+)"',open(os.path.join(res,'values/strings.xml')).read()))
draw=set()
for d in os.listdir(res):
    if d.startswith('drawable') or d.startswith('mipmap'):
        for f in os.listdir(os.path.join(res,d)): draw.add(os.path.splitext(f)[0])
with open(os.path.join(gen,'R.kt'),'w') as o:
    o.write('package com.example\nobject R {\n')
    o.write(' object string {\n'+''.join(f'  const val {s} = {i+1}\n' for i,s in enumerate(sorted(strings)))+' }\n')
    o.write(' object drawable {\n'+''.join(f'  const val {s} = {i+1}\n' for i,s in enumerate(sorted(draw)))+' }\n}\n')
with open(os.path.join(gen,'Entry.kt'),'w') as o:
    o.write('''package com.example
object BuildConfig { const val APPLICATION_ID = "com.nexusultracode.operator" }
class MainActivity : android.app.Activity()
''')
PY

MAIN_FILES=$(find "$SRC/security" "$SRC/ai" "$SRC/agent" "$SRC/control" -name '*.kt'; \
             echo "$SRC/data/NexusEntities.kt" "$SRC/data/NexusDao.kt" "$SRC/data/NexusMemoryRepository.kt" \
                  "$SRC/data/NexusPreferencesRepository.kt" "$SRC/data/NexusDatabase.kt" "$SRC/NexusApplication.kt" "$SRC/MainViewModel.kt")
echo "== compiling main ($(echo $MAIN_FILES | wc -w) files) =="
"$KC" -nowarn -jvm-target 17 -cp "$CP" -d "$OUT/main" $MAIN_FILES \
      $H/stubs/okhttp3/*.kt $H/stubs/okio/*.kt $H/stubs/moshi/*.kt $H/stubs/room/*.kt $H/stubs/core/*.kt $H/stubs/app/*.kt \
      "$OUT/gen/R.kt" "$OUT/gen/Entry.kt" 2>&1 | grep -v '^warning:' | head -60
[ ${PIPESTATUS[0]} -eq 0 ] || { echo "MAIN COMPILE FAILED"; exit 2; }

mkdir -p "$OUT/shims"
"$KC" -nowarn -jvm-target 17 -no-stdlib -cp "$KOTLINC_HOME/lib/kotlin-stdlib.jar" -d "$OUT/shims" $H/shims/Shims.kt 2>&1 | grep -v '^warning:' | head -5

if [ ${#TESTS[@]} -gt 0 ]; then
  echo "== compiling tests =="
  "$KC" -nowarn -jvm-target 17 -Xfriend-paths="$OUT/main" -cp "$CP:$OUT/main" -d "$OUT/test" "${TESTS[@]}" 2>&1 | grep -v '^warning:' | head -60
  [ ${PIPESTATUS[0]} -eq 0 ] || { echo "TEST COMPILE FAILED"; exit 3; }
  if [ ${#CLASSES[@]} -gt 0 ]; then
    echo "== running JUnit =="
    RUNCP="$KOTLINC_HOME/lib/kotlinx-coroutines-core-jvm.jar:$JUNIT:$HAM:$OUT/shims:$OUT/main:$OUT/test:$KOTLINC_HOME/lib/kotlin-stdlib.jar:$KOTLINC_HOME/lib/kotlin-reflect.jar"
    java -cp "$RUNCP" org.junit.runner.JUnitCore "${CLASSES[@]}"
  fi
fi
