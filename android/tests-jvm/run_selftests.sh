#!/usr/bin/env bash
# MiliConfig JVM self-tests: compile the PURE classes (no android imports) plus
# the tests, run each, print PASS/FAIL lines, exit non-zero on any failure.
# Toolchain: JDK 17 (also runs javac --release 11, matching the app bytecode).
set -uo pipefail

JDK=/home/z/my-project/.tools/jdk-17
JAVAC="$JDK/bin/javac"
JAVA="$JDK/bin/java"

APP=/home/z/my-project/MiliConfig/android/app/src/main/java/ir/miliconfig/app
TESTS=/home/z/my-project/MiliConfig/android/tests-jvm
OUT=$(mktemp -d /tmp/mili-selftests.XXXX)
trap 'rm -rf "$OUT"' EXIT

mkdir -p "$OUT/classes" "$OUT/test-classes"

# PURE classes (must stay free of android.* imports)
PURE=(PLog Constants Semver DnsMessage IpGuard Checksums WebLinks PoisonDetector Diag DohClient LocalProxy ClientHelloSplitter DohHttp TlsHttp)
SRC=()
for f in "${PURE[@]}"; do
  SRC+=("$APP/$f.java")
done

echo "== javac (pure classes, --release 11) =="
"$JAVAC" --release 11 -d "$OUT/classes" "${SRC[@]}" || { echo "FAIL compile pure classes"; exit 1; }

echo "== javac (tests) =="
"$JAVAC" --release 11 -cp "$OUT/classes" -d "$OUT/test-classes" \
  "$TESTS/ir/miliconfig/selftest/"*.java \
  "$TESTS/ir/miliconfig/app/"*.java || { echo "FAIL compile tests"; exit 1; }

CP="$OUT/classes:$OUT/test-classes"
STATUS=0
for T in DohSelfTest PoisonDetectorSelfTest DiagSelfTest DohFailFeedbackSelfTest IpGuardSelfTest ProxySelfTest ProxyRecoverySelfTest ProxyHelloShapingSelfTest ClientHelloSplitterSelfTest SemverSelfTest ChecksumSelfTest; do
  echo "== run $T =="
  if "$JAVA" -cp "$CP" "ir.miliconfig.selftest.$T" 2>/dev/null \
     || "$JAVA" -cp "$CP" "ir.miliconfig.app.$T"; then
    echo "PASS $T"
  else
    echo "FAIL $T"
    STATUS=1
  fi
done

if [ "$STATUS" -eq 0 ]; then
  echo "ALL SELFTESTS PASS"
else
  echo "SELFTESTS FAILED"
fi
exit "$STATUS"
