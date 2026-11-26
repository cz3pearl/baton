#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")"
mkdir -p target/classes target/test-classes

find src/main/java -name "*.java" > target/main_sources.txt
javac --release 21 -encoding UTF-8 -d target/classes @target/main_sources.txt
cp -R src/main/resources/* target/classes/

find src/test/java -name "*.java" > target/test_sources.txt
javac --release 21 -encoding UTF-8 -cp target/classes -d target/test-classes @target/test_sources.txt

java -cp target/classes:target/test-classes me.mzj.baton.BatonTest
