#!/usr/bin/env bash
# 从公开源码构建专用 JAR。临时类目录与 Maven 的 target/classes 分开。
set -euo pipefail
if (( $# > 1 )); then echo 'Usage: bash build.sh [local-maven-repository]' >&2; exit 2; fi
repo="${1:-}"
if [[ -n "$repo" ]]; then
  mkdir -p "$repo"
  repo="$(cd "$repo" && pwd -P)"
fi
cd "$(dirname "$0")"
if [[ -n "${JAVA_HOME:-}" ]]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
version="$(awk -F'[<>]' '/^  <version>/{print $3;exit}' pom.xml)"
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo 'Invalid SDK version' >&2; exit 2; }
mkdir -p target
classes="$(mktemp -d target/trace-classes.XXXXXXXX)"
trap 'rm -rf -- "$classes"' EXIT
name="voice-trace-sdk-$version"
javac -encoding UTF-8 --release 17 -d "$classes" src/main/java/com/remond/voice/trace/VoiceTrace.java
jar --create --file "target/$name.jar" -C "$classes" .
if [[ -n "$repo" ]]; then
  entry="$repo/com/remond/voice-trace-sdk/$version"
  mkdir -p "$entry"
  cp "target/$name.jar" "$entry/"
  cp pom.xml "$entry/$name.pom"
fi
echo "target/$name.jar"
