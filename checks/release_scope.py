"""Classify a whole main push. Input is git diff --no-renames --name-only -z."""

import sys


APK_ROOTS = ("app/", "ci/", "scripts/", "services/", "tools/", "gradle/", "preview/arcade/")
APK_FILES = {
    "build.gradle.kts", "settings.gradle.kts", "gradle.properties",
    "preview/world-joystick.js", ".github/workflows/release.yml",
}


def scope(paths):
    apk = unit = instrumented = False
    for path in paths:
        if path.startswith("app/src/test/"):
            unit = True
        elif path.startswith("app/src/androidTest/"):
            instrumented = True
        elif path.startswith("tools/live2d/test/"):
            continue  # All Live2D tests run in the quick job.
        elif path.startswith(APK_ROOTS) or path in APK_FILES:
            apk = True
    # Output only fixed names and booleans. Never put a path into the runner's
    # command file, even for file names containing line breaks.
    return {"apk": apk, "unit": unit, "instrumented": instrumented}


if __name__ == "__main__":
    changed = sys.stdin.buffer.read().decode("utf-8", errors="surrogateescape").split("\0")
    for key, enabled in scope(changed).items():
        print(f"{key}={str(enabled).lower()}")
