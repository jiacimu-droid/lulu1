"""Routing tests independent of Android build tools and GitHub runner state."""

from pathlib import Path
import unittest

from release_scope import APK_FILES, APK_ROOTS, scope


class ReleaseScopeTest(unittest.TestCase):
    def test_existing_apk_paths_are_still_dispatched(self):
        workflow = (Path(__file__).resolve().parents[1] / ".github/workflows/release.yml").read_text()
        watch = workflow.split("    paths:\n", 1)[1].split("  workflow_dispatch:", 1)[0]
        for path in sorted(APK_FILES) + [root + "**" for root in APK_ROOTS]:
            with self.subTest(path=path):
                self.assertIn(f"- '{path}'", watch)
                self.assertTrue(scope([path.replace("**", "sample")])["apk"])
        self.assertNotIn("!app/src/test/", watch)
        self.assertNotIn("!tools/live2d/test/", watch)
        self.assertIn("'checks/**'", watch)
        self.assertIn("'LOGIC_CONTRACTS.md'", watch)

    def test_only_tests_and_docs_never_publish(self):
        self.assertEqual({"apk": False, "unit": True, "instrumented": False},
            scope(["app/src/test/java/MainTest.kt", "app/src/test/resources/input.json", "README.md"]))
        self.assertEqual({"apk": False, "unit": False, "instrumented": True},
            scope(["app/src/androidTest/java/Boot.kt"]))
        self.assertFalse(any(scope(["tools/live2d/test/parameters.mjs", "checks/test_release_scope.py",
            "LOGIC_CONTRACTS.md", "docs/architecture/LULU_EXPERIENCE_ROADMAP.md"]).values()))

    def test_mixed_changes_and_moves_out_of_production_keep_the_apk(self):
        # --no-renames presents both paths even when a file crosses a boundary.
        for paths in (["app/src/main/Old.kt", "app/src/test/Old.kt"],
                      ["app/src/test/A.kt", "tools/live2d/src/stage.js"],
                      ["app/src/test/a\napk=false.kt", "app/src/main/Live.kt"]):
            self.assertTrue(scope(paths)["apk"])
            self.assertTrue(scope(paths)["unit"])
        self.assertTrue(scope(["app/src/testing/helper.kt"])["apk"])
        self.assertFalse(scope(["app/src/test/odd\napk=true.kt"])["apk"])


if __name__ == "__main__":
    unittest.main()
