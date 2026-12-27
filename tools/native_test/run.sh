#!/usr/bin/env bash
# Builds the ramfill core for desktop Linux and runs the test harness three times:
# optimised, with AddressSanitizer + UBSan, and with ThreadSanitizer.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
src="$here/../../app/src/main/cpp"
out="${TMPDIR:-/tmp}/ramfill_native_test"
mkdir -p "$out"
common=(-std=c11 -Wall -Wextra -Werror -DRAMFILL_TESTING -I"$src" "$src/ramfill.c" "$here/test_ramfill.c" -lpthread -lm)

echo "== optimised build"
gcc -O2 "${common[@]}" -o "$out/test_o2"
"$out/test_o2"

echo "== address + undefined behaviour sanitizers"
gcc -O1 -g -fsanitize=address,undefined -fno-omit-frame-pointer "${common[@]}" -o "$out/test_asan"
"$out/test_asan"

echo "== thread sanitizer"
gcc -O1 -g -fsanitize=thread -DRF_SKIP_RSS "${common[@]}" -o "$out/test_tsan"
"$out/test_tsan"
