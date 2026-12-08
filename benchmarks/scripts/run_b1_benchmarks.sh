#!/usr/bin/env bash
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"

cd "${REPO_ROOT}" || exit 1

TESTS=(
  testB1DatasetSizeSweep
  testB1MappingSizeSweep
  testB1JoinFanOutSweep
  testB1RealisticBibliMapping
  testB1EditLocalitySweep
)

PASSED=()
FAILED=()

for t in "${TESTS[@]}"; do
  echo "=== Running ${t} ==="
  if systemd-run --user --scope \
      -p MemoryMax=5G \
      -p MemorySwapMax=0 \
      timeout -k 10s 8m \
      env JAVA_HOME=/usr/lib/jvm/java-25-openjdk MAVEN_OPTS=-Xmx384m \
      mvn -f benchmarks/pom.xml test -Dtest="ResponsivenessBenchmarkTest#${t}" "$@"; then
    PASSED+=("${t}")
  else
    status=$?
    echo "WARNING: ${t} stopped early (exit ${status}) — continuing with remaining tests."
    FAILED+=("${t} (exit ${status})")
  fi
done

echo ""
echo "=== B1 Benchmark Summary ==="
echo "Passed (${#PASSED[@]}): ${PASSED[*]:-none}"
if [ "${#FAILED[@]}" -gt 0 ]; then
  echo "Stopped/Failed (${#FAILED[@]}): ${FAILED[*]}"
  exit 1
fi
