#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
if [[ -n "${JAVA_HOME:-}" ]]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
unset VOICE_TRACE_URL VOICE_TRACE_TOKEN
export VOICE_TRACE_LINKS=1
artifact="$(bash build.sh)"
javac -encoding UTF-8 --release 17 --add-modules jdk.httpserver -cp "$artifact" -d target/test-classes tests/VoiceTraceCheck.java
java --add-modules jdk.httpserver -cp "$artifact:target/test-classes" VoiceTraceCheck
