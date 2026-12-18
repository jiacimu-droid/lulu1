#!/usr/bin/env bash
# Pure Kotlin product code + its real JUnit tests. No Android SDK or model calls.
set -euo pipefail
cd "$(dirname "$0")/.."

if ! command -v kotlinc >/dev/null; then
  echo "Kotlin CLI missing. Install Kotlin 2.0.21 or use :app:testPhoneUnitTest." >&2
  exit 2
fi

# Reuse local dependencies only. An explicit classpath also works without Gradle.
if [[ -z "${JUNIT_CP:-}" ]]; then
  cache="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1"
  shopt -s nullglob
  junit=("$cache"/junit/junit/4.13.2/*/junit-4.13.2.jar)
  hamcrest=("$cache"/org.hamcrest/hamcrest-core/1.3/*/hamcrest-core-1.3.jar)
  if (( ${#junit[@]} == 0 || ${#hamcrest[@]} == 0 )); then
    echo "Set JUNIT_CP to the JUnit 4.13.2 and Hamcrest Core 1.3 jars (see VERIFICATION.md)." >&2
    exit 2
  fi
  JUNIT_CP="${junit[0]}:${hamcrest[0]}"
fi

out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
main=app/src/main/java/com/jiacimu/lulu
tests=app/src/test/java/com/jiacimu/lulu
sources=("$main/data/CharacterSceneCadence.kt")
classes=()
for unit in data/ReceiptLoop data/ProactivePerceptionRecoveryPolicy \
    data/PromptRuleAssemblyPolicy ai/PromptCacheSectionOrder \
    CallSilencePolicy CallAudioRecoveryPolicy PhoneMicSegmentPolicy \
    system/LuluAccessibilityEventBudget; do
  sources+=("$main/$unit.kt" "$tests/${unit}Test.kt")
  classes+=("com.jiacimu.lulu.${unit//\//.}Test")
done
kotlinc -classpath "$JUNIT_CP" "${sources[@]}" -include-runtime -d "$out/smoke.jar"
java -ea -cp "$out/smoke.jar:$JUNIT_CP" org.junit.runner.JUnitCore "${classes[@]}"
