#!/usr/bin/env bash
# Linux/macOS equivalent of build.ps1: compile (--release 17), run the 3 test suites, then package the JAR.
#   ./build.sh            -> compile + test + package dist/theMythOfCrawl-crawler.jar
#   ./build.sh --no-jar   -> compile + test only
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
LIB_JAR="$ROOT/lib/montoya-api.jar"
BUILD_MAIN="$ROOT/build/classes/main"
BUILD_TEST="$ROOT/build/classes/test"
DIST_DIR="$ROOT/dist"
OUT_JAR="$DIST_DIR/theMythOfCrawl-crawler.jar"

[ -f "$LIB_JAR" ] || { echo "Missing Montoya API JAR at $LIB_JAR" >&2; exit 1; }

rm -rf "$BUILD_MAIN" "$BUILD_TEST"
mkdir -p "$BUILD_MAIN" "$BUILD_TEST" "$DIST_DIR"

mapfile -t MAIN_SOURCES < <(find "$ROOT/src/main/java" -name '*.java')
echo "Compiling ${#MAIN_SOURCES[@]} main Java files (--release 17)..."
javac --release 17 -encoding UTF-8 -Xlint:unchecked,deprecation -cp "$LIB_JAR" -d "$BUILD_MAIN" "${MAIN_SOURCES[@]}"

if [ -d "$ROOT/src/main/resources" ]; then
  cp -R "$ROOT/src/main/resources/." "$BUILD_MAIN/"
fi

mapfile -t TEST_SOURCES < <(find "$ROOT/src/test/java" -name '*.java')
if [ "${#TEST_SOURCES[@]}" -gt 0 ]; then
  echo "Compiling ${#TEST_SOURCES[@]} test Java files..."
  javac --release 17 -encoding UTF-8 -Xlint:unchecked,deprecation -cp "$BUILD_MAIN:$LIB_JAR" -d "$BUILD_TEST" "${TEST_SOURCES[@]}"
  RUN_CP="$BUILD_TEST:$BUILD_MAIN:$LIB_JAR"
  cd "$ROOT"
  for suite in CrawlerUnitTests DeepCrawlerTests BlueprintGuardTests InventoryUpgradeTests AccountAndCoverageTests; do
    echo "Running $suite..."
    java -Djava.awt.headless=true -cp "$RUN_CP" "com.mythofcrawl.crawler.$suite"
  done
fi

if [ "${1:-}" != "--no-jar" ]; then
  echo "Packaging JAR: $OUT_JAR..."
  jar --create --file "$OUT_JAR" -C "$BUILD_MAIN" .
  echo "SUCCESS! Extension JAR ready at: $OUT_JAR"
fi
