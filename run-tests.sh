#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OUT_DIR="${ROOT_DIR}/code/out"

rm -rf "${OUT_DIR}"
mkdir -p "${OUT_DIR}"

echo "Compiling Java 21 demos and tests with -Xlint:all -Werror..."
javac --release 21 -Xlint:all -Werror -d "${OUT_DIR}" \
  "${ROOT_DIR}/code/src/main/java/dev/prodrescue/java21/ConcurrencyDemos.java" \
  "${ROOT_DIR}/code/src/main/java/dev/prodrescue/java21/MemoryAndCollectionsDemos.java" \
  "${ROOT_DIR}/code/src/test/java/dev/prodrescue/java21/JavaInterviewDemosTest.java"

echo "Running Java 21 test suite..."
java -cp "${OUT_DIR}" dev.prodrescue.java21.JavaInterviewDemosTest

rm -rf "${OUT_DIR}"
