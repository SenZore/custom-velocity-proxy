#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
if [ "$#" -ne 3 ]; then
    echo "Usage: bash build.sh <velocity.jar> <initialized Paper directory> <output directory>" >&2
    exit 2
fi
velocity_jar=$(realpath "$1")
paper_home=$(realpath "$2")
mkdir -p "$3"
out=$(realpath "$3")
paper_jar=$(find "$paper_home/versions" -type f -name 'paper-*.jar' -print -quit)
if [ -z "$paper_jar" ]; then
    echo "Start Paper once to unpack its server JAR and libraries." >&2
    exit 1
fi
paper_libs=$(find "$paper_home/libraries" -type f -name '*.jar' -printf '%p:')
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
mkdir "$work/proxy" "$work/lobby"
javac --release 25 -proc:none -cp "$velocity_jar" -d "$work/proxy" shared/*.java velocity/*.java
javac --release 25 -proc:none -cp "$paper_libs$paper_jar" -d "$work/lobby" shared/*.java lobby/*.java
jar cf "$out/smp-waiting.jar" -C "$work/proxy" . -C velocity velocity-plugin.json
jar cf "$out/world-selector.jar" -C "$work/lobby" . -C lobby plugin.yml
