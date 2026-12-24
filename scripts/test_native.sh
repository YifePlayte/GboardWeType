#!/usr/bin/env bash
# Host-side tests for jinterop.c helpers (line protocol, candidate cache, event queue).
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
CC=${CC:-cc}
OUT=$(mktemp "${TMPDIR:-/tmp}/gwt_jinterop_test.XXXXXX")
trap 'rm -f "$OUT"' EXIT

"$CC" -std=c11 -O1 -g -Wno-discarded-qualifiers \
  -I"$ROOT/app/src/main/cpp" \
  "$ROOT/app/src/testNative/jinterop_test.c" \
  "$ROOT/app/src/main/cpp/fake_jni_table.c" \
  "$ROOT/app/src/main/cpp/daemon_protocol.c" \
  "$ROOT/app/src/main/cpp/daemon_candidates.c" \
  -o "$OUT" -ldl -lpthread -lm
"$OUT"
