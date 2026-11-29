#!/usr/bin/env bash
# MiliConfig real-network test (v1.0.12): full WebView-path simulation on the
# LIVE network + individual failure modes. Needs internet; NOT a selftest.
set -uo pipefail

JDK=/home/z/my-project/.tools/jdk-17
JAVAC="$JDK/bin/javac"
JAVA="$JDK/bin/java"

APP=/home/z/my-project/MiliConfig/android/app/src/main/java/ir/miliconfig/app
TESTS=/home/z/my-project/MiliConfig/android/tests-jvm
OUT=$(mktemp -d /tmp/mili-realnet.XXXX)
trap 'rm -rf "$OUT"' EXIT

mkdir -p "$OUT/classes" "$OUT/test-classes"

PURE=(PLog Constants Semver DnsMessage IpGuard Checksums WebLinks PoisonDetector Diag DohClient DohHttp TlsHttp LocalProxy ClientHelloSplitter)
SRC=()
for f in "${PURE[@]}"; do SRC+=("$APP/$f.java"); done

"$JAVAC" --release 11 -d "$OUT/classes" "${SRC[@]}" || { echo "FAIL compile pure"; exit 1; }
"$JAVAC" --release 11 -cp "$OUT/classes" -d "$OUT/test-classes" \
  "$TESTS/ir/miliconfig/selftest/RealNetTest.java" || { echo "FAIL compile test"; exit 1; }

"$JAVA" -cp "$OUT/classes:$OUT/test-classes" ir.miliconfig.selftest.RealNetTest
exit $?
