#!/usr/bin/env bash
# Pure Kotlin/HTTP tests on any JDK 17 host, including ARM64 without Android SDK.
set -euo pipefail
cd "$(dirname "$0")"
cache="$PWD/.client-test-cache"
mkdir -p "$cache/classes"
fetch() {
    local coordinate="$1" target="$cache/${1##*/}" checksum
    if [[ ! -s "$target" ]]; then
        curl -fsSL --retry 3 --connect-timeout 10 --max-time 180 "https://repo.maven.apache.org/maven2/$coordinate" -o "$target.part"
        checksum="$(curl -fsSL --retry 3 --max-time 30 "https://repo.maven.apache.org/maven2/$coordinate.sha1")"
        if command -v sha1sum >/dev/null; then
            printf '%s  %s\n' "$checksum" "$target.part" | sha1sum -c - >/dev/null
        else
            printf '%s  %s\n' "$checksum" "$target.part" | shasum -a 1 -c - >/dev/null
        fi
        mv "$target.part" "$target"
    fi
}
coordinates=(
    org/jetbrains/kotlin/kotlin-compiler-embeddable/2.0.21/kotlin-compiler-embeddable-2.0.21.jar
    org/jetbrains/kotlin/kotlin-stdlib/2.0.21/kotlin-stdlib-2.0.21.jar
    org/jetbrains/kotlin/kotlin-script-runtime/2.0.21/kotlin-script-runtime-2.0.21.jar
    org/jetbrains/kotlin/kotlin-reflect/1.6.10/kotlin-reflect-1.6.10.jar
    org/jetbrains/kotlin/kotlin-daemon-embeddable/2.0.21/kotlin-daemon-embeddable-2.0.21.jar
    org/jetbrains/intellij/deps/trove4j/1.0.20200330/trove4j-1.0.20200330.jar
    org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.8.1/kotlinx-coroutines-core-jvm-1.8.1.jar
    org/jetbrains/annotations/23.0.0/annotations-23.0.0.jar
    com/google/code/gson/gson/2.10.1/gson-2.10.1.jar
    junit/junit/4.13.2/junit-4.13.2.jar
    org/hamcrest/hamcrest-core/1.3/hamcrest-core-1.3.jar
)
for coordinate in "${coordinates[@]}"; do fetch "$coordinate"; done
jars=("$cache"/*.jar)
classpath="$(IFS=:; printf '%s' "${jars[*]}")"
# Android resources, BitmapFactory and Room/Robolectric are exercised by Gradle.
sources=()
tests=()
for module in protocol phone-app; do
    package="${module%-app}"
    for source in "$module"/src/{main,test}/java/com/inspection/demo/"$package"/*.kt; do
        case "$source" in */EvidenceArchive*.kt) continue ;; esac
        if grep -Eq '^import (androidx?|org\.robolectric|com\.rokid)\.|BuildConfig\.|@RunWith\(Robolectric' "$source"; then
            continue
        fi
        sources+=("$source")
        case "$source" in */src/test/*Test.kt) tests+=("com.inspection.demo.$package.$(basename "$source" .kt)") ;; esac
    done
done
java -cp "$classpath" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 1.8 \
    -classpath "$classpath" -d "$cache/classes" "${sources[@]}"
java -cp "$cache/classes:$classpath" org.junit.runner.JUnitCore "${tests[@]}"
