#!/usr/bin/env bash
# Builds examples/genrules twice, with a source change in between, and checks
# the differ's report on the two execution logs.
#
# Usage: scripts/integration_test.sh BAZEL DIFFER_JAR
#
# BAZEL is the Bazel (or bazelisk) binary used to build the example; set
# USE_BAZEL_VERSION to pick a version with bazelisk. DIFFER_JAR is the deploy
# jar from `bazel build //:differ_deploy.jar`, run with $JAVA (default: java).
set -euo pipefail

bazel=${1:?usage: $0 BAZEL DIFFER_JAR}
jar=${2:?usage: $0 BAZEL DIFFER_JAR}
java=${JAVA:-java}

root=$(cd "$(dirname "$0")/.." && pwd)
jar=$(cd "$(dirname "$jar")" && pwd)/$(basename "$jar")
work=$(mktemp -d)
cleanup() {
  (cd "$work/ws" && "$bazel" shutdown >/dev/null 2>&1) || true
  rm -rf "$work"
}
trap cleanup EXIT

cp -R "$root/examples/genrules/." "$work/ws"
cd "$work/ws"

"$bazel" build --execution_log_compact_file="$work/before.log" //...
"$bazel" clean
echo changed > a.txt
"$bazel" build --execution_log_compact_file="$work/after.log" //...

report=$("$java" -jar "$jar" "$work/before.log" "$work/after.log")
echo "$report"

expect() {
  if ! grep -qE -- "$1" <<<"$report"; then
    echo "FAIL: report does not match: $1" >&2
    exit 1
  fi
}

expect '^Spawns: 6 before, 6 after$'
expect '^Matched: 1 identical, 5 different$'
expect '^Unmatched: 0 only before, 0 only after$'
# Editing a.txt affects a, b and c.
expect '^1\. file: a\.txt$'
expect '^   3 spawns taking [0-9.ms]+, first: Genrule .*/a\.out \[//:a\]$'
# The stamp genrule writes $RANDOM, which affects stamp and e.
expect '^2\. nondeterministic spawn: Genrule .*/stamp\.out \[//:stamp\]$'
expect '^   2 spawns taking [0-9.ms]+, first: Genrule .*/stamp\.out \[//:stamp\]$'

echo PASS
