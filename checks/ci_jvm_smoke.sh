#!/usr/bin/env bash
# Bootstrap just the CI runner. The developer's run_jvm_smoke.sh stays offline.
set -euo pipefail
cd "$(dirname "$0")/.."
temp=$(mktemp -d)
trap 'rm -rf "$temp"' EXIT

fetch() {
    local name=$1 digest=$2 url=$3
    curl -fsSL --retry 3 --connect-timeout 15 --max-time 120 "$url" -o "$temp/$name"
    printf '%s  %s\n' "$digest" "$temp/$name" | sha256sum -c -
}

fetch kotlin.zip 0352c0a45bd22f80f6b26e485cd04da8047baa5de54865281fb9f89a4a7bcf2a \
    https://github.com/JetBrains/kotlin/releases/download/v2.0.21/kotlin-compiler-2.0.21.zip
fetch junit.jar 8e495b634469d64fb8acfa3495a065cbacc8a0fff55ce1e31007be4c16dc57d3 \
    https://repo.maven.apache.org/maven2/junit/junit/4.13.2/junit-4.13.2.jar
fetch hamcrest.jar 66fdef91e9739348df7a096aa384a5685f4e875584cce89386a7a47251c4d8e9 \
    https://repo.maven.apache.org/maven2/org/hamcrest/hamcrest-core/1.3/hamcrest-core-1.3.jar
unzip -q "$temp/kotlin.zip" -d "$temp"
export PATH="$temp/kotlinc/bin:$PATH"
export JUNIT_CP="$temp/junit.jar:$temp/hamcrest.jar"
bash checks/run_jvm_smoke.sh
