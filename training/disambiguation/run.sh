#!/usr/bin/env bash
# Unified launcher for the Java stages of the Turkish disambiguation training pipeline.
set -euo pipefail

usage() {
  cat <<'EOF'
Usage: run.sh <stage> [args...]

Stages:
  refine      Clean raw .txt corpora into length-bounded, 0-Unk refined .txt files
  select      Select unbiased test slices and diverse training slices
  candidates  Export minimal candidate parse JSONL files for selected slices
  train       Train a compressed FastPerceptronAmbiguityResolver binary model

Pass --help after any stage name to see its options (e.g. ./run.sh select --help).
Override JVM flags via JAVA_OPTS (e.g. JAVA_OPTS="-Xmx16g" ./run.sh select ...).
EOF
}

if [[ $# -lt 1 || "$1" == "-h" || "$1" == "--help" ]]; then
  usage
  exit 0
fi

STAGE="$1"
shift

case "$STAGE" in
  refine)
    MAIN_CLASS="zemberek.training.disambiguation.RefineCorpus"
    DEFAULT_JAVA_OPTS="-Xmx8g"
    ;;
  select)
    MAIN_CLASS="zemberek.training.disambiguation.SentenceSelector"
    DEFAULT_JAVA_OPTS="-Xmx4g -XX:+UseG1GC"
    ;;
  candidates)
    MAIN_CLASS="zemberek.training.disambiguation.SliceCandidateGenerator"
    DEFAULT_JAVA_OPTS="-Xmx8g"
    ;;
  train)
    MAIN_CLASS="zemberek.morphology.ambiguity.fast.TrainFastAmbiguityModel"
    DEFAULT_JAVA_OPTS="-Xmx8g"
    ;;
  *)
    echo "Unknown stage: $STAGE" >&2
    usage >&2
    exit 1
    ;;
esac

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(git -C "$SCRIPT_DIR" rev-parse --show-toplevel 2>/dev/null || (cd "$SCRIPT_DIR/../.." && pwd))"
CP_FILE="$REPO_ROOT/training/target/pipeline.classpath"

needs_build() {
  [[ ! -d "$REPO_ROOT/training/target/classes" || ! -f "$CP_FILE" ]] && return 0
  [[ "$REPO_ROOT/training/pom.xml" -nt "$CP_FILE" || "$REPO_ROOT/pom.xml" -nt "$CP_FILE" ]] && return 0
  [[ -n "$(find "$REPO_ROOT/training/src" -name '*.java' -newer "$CP_FILE" -print -quit 2>/dev/null)" ]] && return 0
  return 1
}

if needs_build; then
  mvn -f "$REPO_ROOT/pom.xml" -q compile dependency:build-classpath -pl training -am -DskipTests \
    -DincludeScope=runtime -Dmdep.outputFile=target/pipeline.classpath
  touch "$CP_FILE"
fi

CP="$REPO_ROOT/training/target/classes:$REPO_ROOT/morphology/target/classes:$REPO_ROOT/tokenization/target/classes:$REPO_ROOT/core/target/classes:$(cat "$CP_FILE")"

# shellcheck disable=SC2206
JVM_FLAGS=(${JAVA_OPTS:-$DEFAULT_JAVA_OPTS})
exec java "${JVM_FLAGS[@]}" -cp "$CP" "$MAIN_CLASS" "$@"
