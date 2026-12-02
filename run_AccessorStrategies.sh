#!/bin/bash
#
# Runs the AccessorStrategies benchmark against hibernate-orm 8.1.0-SNAPSHOT, comparing the
# "generated" (ByteBuddy) and "reflection" PropertyAccess strategies configured via
# org.hibernate.cfg.AccessorSettings#ACCESSOR_STRATEGY, collecting an async-profiler CPU
# flamegraph for each.
#
# This is a simplified version of the setup used by
# https://github.com/hibernate/hibernate-validator/blob/main/performance/scripts/run-benchmarks.sh
# (async-profiler bootstrap + CPU pinning), trimmed down to what this single benchmark needs.
#
# Prerequisites:
#   - hibernate-core/hibernate-testing 8.1.0-SNAPSHOT published to mavenLocal (see basic/build.gradle)
#   - async-profiler downloaded to ASYNC_PROFILER_HOME (defaults to ~/async-profiler), see
#     https://github.com/async-profiler/async-profiler/releases
#
set -euo pipefail

usage() {
  echo "Usage: $0 [-p|--param strategy=GENERATED,REFLECTION] [-c|--count N] [-f|--forks N]"
  echo
  echo "  Runs the AccessorStrategies JMH benchmark for both accessor strategies in one"
  echo "  invocation, pinning to non-hybrid/P-cores when detectable, and producing one"
  echo "  async-profiler CPU flamegraph per strategy under results/."
}

if [[ "${1:-}" == "-h" || "${1:-}" == "--help" ]]; then
  usage
  exit 0
fi

ASYNC_PROFILER_HOME="${ASYNC_PROFILER_HOME:-$HOME/async-profiler}"
if [[ ! -f "${ASYNC_PROFILER_HOME}/lib/libasyncProfiler.so" ]]; then
  echo "async-profiler not found at ${ASYNC_PROFILER_HOME}/lib/libasyncProfiler.so" >&2
  echo "Set ASYNC_PROFILER_HOME, or download a release from https://github.com/async-profiler/async-profiler/releases" >&2
  exit 1
fi

COUNT="${COUNT:-48217}"
FORKS="${FORKS:-2}"
RESULTS_DIR="$(pwd)/results/$(date -u '+%Y%m%d-%H%M%S')-AccessorStrategies"
mkdir -p "${RESULTS_DIR}"

# --- Optional CPU pinning (Linux only, hybrid-CPU P-core detection; simplified from the
#     hibernate-validator reference script) ---
TASKSET_PREFIX=()
if command -v taskset >/dev/null 2>&1 && [[ -f /sys/devices/system/cpu/cpu0/cpufreq/base_frequency ]]; then
  declare -A freq_map
  max_freq=0
  for cpu_dir in /sys/devices/system/cpu/cpu[0-9]*; do
    freq_file="${cpu_dir}/cpufreq/base_frequency"
    [[ -f "${freq_file}" ]] || continue
    cpu_id="${cpu_dir##*cpu}"
    freq="$(<"${freq_file}")"
    freq_map["${freq}"]+="${cpu_id} "
    (( freq > max_freq )) && max_freq=${freq}
  done
  if (( ${#freq_map[@]} > 1 )); then
    p_cores="$(echo "${freq_map[${max_freq}]}" | xargs | tr ' ' ',')"
    echo "Hybrid CPU detected, pinning to P-cores: ${p_cores}"
    TASKSET_PREFIX=(taskset -c "${p_cores}")
  else
    echo "Uniform CPU frequencies detected; running unpinned."
  fi
else
  echo "No base_frequency info / no taskset available; running unpinned."
fi

{
  echo "=== Benchmark environment ==="
  echo "Date (UTC):   $(date -u '+%Y-%m-%dT%H:%M:%SZ')"
  echo "Git SHA:      $(git rev-parse --short HEAD 2>/dev/null || echo 'N/A')"
  echo "OS:           $(uname -srm)"
  echo "CPU cores:    $(nproc)"
  echo "CPU pinning:  ${TASKSET_PREFIX[*]:-none}"
  java -version 2>&1
} | tee "${RESULTS_DIR}/environment.txt"

# Note: this box's checked-in ./gradlew wrapper (Gradle 8.4) predates this JDK and fails with
# "Unsupported class file major version"; fall back to a system `gradle` if the wrapper fails.
if ! ./gradlew :hibernate-orm-benchmark-basic:jmhJar -Porm=8.1; then
  echo "./gradlew failed (likely a JDK/wrapper mismatch); retrying with system 'gradle'..." >&2
  gradle :hibernate-orm-benchmark-basic:jmhJar -Porm=8.1
fi

JAR="basic/target/libs/hibernate-orm-benchmark-basic-1.0-SNAPSHOT-jmh.jar"

rm -rf /tmp/org.hibernate.benchmark.enhancement.AccessorStrategies*

echo "Running AccessorStrategies (count=${COUNT}, forks=${FORKS}) for both strategies..."
"${TASKSET_PREFIX[@]}" java -jar "${JAR}" AccessorStrategies \
  -p strategy=GENERATED,REFLECTION -p count="${COUNT}" \
  -f "${FORKS}" -wi 5 -w 2s -i 5 -r 2s \
  -prof gc \
  -prof "async:rawCommand=features=vtable;event=cpu;output=jfr;dir=/tmp;libPath=${ASYNC_PROFILER_HOME}/lib/libasyncProfiler.so" \
  -rf json -rff "${RESULTS_DIR}/jmh-result.json" \
  2>&1 | tee "${RESULTS_DIR}/jmh-output.txt"

echo "Converting JFR recordings to CPU flamegraphs..."
for strategy in GENERATED REFLECTION; do
  jfr_files=$(find /tmp -maxdepth 1 -type d -iname "org.hibernate.benchmark.enhancement.AccessorStrategies*strategy-${strategy}" 2>/dev/null)
  for dir in ${jfr_files}; do
    jfr_file="${dir}/jfr-cpu.jfr"
    [[ -f "${jfr_file}" ]] || continue
    out_html="${RESULTS_DIR}/flamegraph-${strategy}-cpu.html"
    "${ASYNC_PROFILER_HOME}/bin/jfrconv" --cpu --lines --title "AccessorStrategies (${strategy}, count=${COUNT})" "${jfr_file}" "${out_html}"
    echo "Flamegraph: ${out_html}"
  done
done

echo "Done. Results in ${RESULTS_DIR}"
