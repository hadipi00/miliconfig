#!/usr/bin/env bash
# ============================================================================
# MiliConfig — Windows client build (cross-compiled on Linux with .NET 8)
#
#   1. Run MiliConfig.SelfTest on Linux (must pass: "RESULT: X/Y passed").
#   2. dotnet publish MiliConfig.App for win-x64 (self-contained, WPF + WebView2).
#   3. Build the portable zip (publish output + portable.marker + README).
#   4. If NSIS (makensis) is available, build the installer exe and zip it;
#      otherwise print a clear notice (the .nsi script ships with the repo).
#   5. Print the artifact list with sha256 sums.
# ============================================================================
set -euo pipefail

DOTNET=/home/z/my-project/.tools/dotnet/dotnet
VER=1.0.9
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WIN_DIR="$ROOT/windows"
OUT_DIR="$ROOT/release-out"

export DOTNET_ROOT=/home/z/my-project/.tools/dotnet
export DOTNET_CLI_TELEMETRY_OPTOUT=1
export DOTNET_NOLOGO=1

cd "$WIN_DIR"

echo "== [1/4] SelfTest (Linux) =="
set +e
SELFTEST_OUT=$("$DOTNET" run --project MiliConfig.SelfTest -c Release 2>&1)
SELFTEST_RC=$?
set -e
echo "$SELFTEST_OUT"
if [ $SELFTEST_RC -ne 0 ]; then
  echo "SELFTEST FAILED (exit $SELFTEST_RC)" >&2
  exit 1
fi
RESULT_LINE=$(echo "$SELFTEST_OUT" | grep -E '^RESULT:' || true)
if [ -z "$RESULT_LINE" ]; then
  echo "SELFTEST FAILED: no RESULT line" >&2
  exit 1
fi
echo "SelfTest OK: $RESULT_LINE"

echo
echo "== [2/4] Publish MiliConfig.App (win-x64, self-contained) =="
rm -rf "$OUT_DIR/publish"
"$DOTNET" publish MiliConfig.App -c Release -r win-x64 --self-contained true \
  -p:EnableWindowsTargeting=true \
  -p:DebugType=none -p:DebugSymbols=false \
  -o "$OUT_DIR/publish"

EXE="$OUT_DIR/publish/MiliConfig.exe"
if [ ! -f "$EXE" ]; then
  echo "PUBLISH FAILED: $EXE missing" >&2
  exit 1
fi
echo "Published: $EXE ($(du -h "$EXE" | cut -f1))"

echo
echo "== [3/4] Portable zip =="
STAGING="$OUT_DIR/portable-staging"
rm -rf "$STAGING"
mkdir -p "$STAGING"
cp -r "$OUT_DIR/publish/." "$STAGING/"
cp "$ROOT/windows/portable/README.md" "$STAGING/README-portable.md"
touch "$STAGING/portable.marker"
( cd "$STAGING" && zip -qr "../MiliConfig-${VER}-portable.zip" . )
PORTABLE_ZIP="$OUT_DIR/MiliConfig-${VER}-portable.zip"
rm -rf "$STAGING"
echo "Portable: $PORTABLE_ZIP ($(du -h "$PORTABLE_ZIP" | cut -f1))"

echo
echo "== [4/4] NSIS installer =="
INSTALLER_ZIP=""
NSIS_BIN="$(command -v makensis || true)"
NSIS_ROOT="/home/z/my-project/.tools/nsis-root"
NSIS_FLAGS=()
if [ -z "$NSIS_BIN" ] && [ -x "$NSIS_ROOT/usr/bin/makensis" ]; then
  NSIS_BIN="$NSIS_ROOT/usr/bin/makensis"
  NSIS_FLAGS=(-X"!addincludedir $NSIS_ROOT/usr/share/nsis/Include" -X"!addplugindir $NSIS_ROOT/usr/share/nsis/Plugins/x86-unicode")
fi
if [ -n "$NSIS_BIN" ]; then
  # NSIS resolves relative paths against the script's own directory — build from a
  # root-level copy (proven jasaz convention) so repo-relative paths work on POSIX:
  ( cd "$ROOT" && \
    cp windows/installer/miliconfig.nsi "$ROOT/.nsi-build.nsi" && \
    sed -i "s#^OutFile .*#OutFile \"$OUT_DIR/MiliConfig-${VER}-installer.exe\"#" "$ROOT/.nsi-build.nsi" && \
    NSISDIR="$NSIS_ROOT/usr/share/nsis" "$NSIS_BIN" "${NSIS_FLAGS[@]}" .nsi-build.nsi && \
    rm -f "$ROOT/.nsi-build.nsi" )
  INSTALLER_EXE="$OUT_DIR/MiliConfig-${VER}-installer.exe"
  if [ -f "$INSTALLER_EXE" ]; then
    ( cd "$OUT_DIR" && zip -qj "MiliConfig-${VER}-installer.zip" "MiliConfig-${VER}-installer.exe" )
    INSTALLER_ZIP="$OUT_DIR/MiliConfig-${VER}-installer.zip"
    echo "Installer: $INSTALLER_EXE (+ installer zip)"
  else
    echo "NSIS ran but installer exe not found" >&2
    exit 1
  fi
else
  echo "NOTICE: NSIS unavailable — installer exe not built; windows/installer/miliconfig.nsi script provided."
  echo "        Build it on a machine with NSIS 3:  makensis windows/installer/miliconfig.nsi  (from repo root)"
fi

echo
echo "== Artifacts =="
ls -la "$OUT_DIR"
echo
sha256sum "$PORTABLE_ZIP"
[ -n "$INSTALLER_ZIP" ] && sha256sum "$INSTALLER_ZIP" || true
sha256sum "$EXE"
echo
echo "BUILD OK (version $VER)"
