#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")"
mkdir -p target/classes

find src/main/java -name "*.java" > target/main_sources.txt
javac --release 21 -encoding UTF-8 -d target/classes @target/main_sources.txt
cp -R src/main/resources/* target/classes/

exec java -cp target/classes me.mzj.baton.BatonApp "$@"
