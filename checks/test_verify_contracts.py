"""Verify Git behavior in disposable repositories, never in the developer's checkout."""

from pathlib import Path
import subprocess
import unittest
from tempfile import TemporaryDirectory

from verify_contracts import DOCUMENT, SOURCE, verify


TABLE = "".join(f"| L-{number:02d} | protected rule |\n" for number in range(1, 11))
DOC = TABLE + "\n## 实现核对入口（非契约条文）\nnotes\n"
FIRST = "// @LOCKED-LOGIC [L-01] preserve history\n"
SECOND = "/** @LOCKED-LOGIC [L-10] ordinary clock */\n"
CODE = FIRST + "fun retain() = true\n" + SECOND + "const val DEFAULT = 300\n"


class ContractCheckTest(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.doc = self.root / DOCUMENT
        self.doc.write_text(DOC, encoding="utf-8")
        self.source = self.root / SOURCE / "folder with spaces" / "任务.kt"
        self.source.parent.mkdir(parents=True)
        self.write(CODE)
        self.git("init", "-q")
        self.git("add", ".")
        self.git("commit", "-qm", "baseline")

    def git(self, *args):
        subprocess.run(["git", "-c", "user.name=Test", "-c", "user.email=test@localhost",
                        "-c", "commit.gpgsign=false", *args], cwd=self.root, check=True)

    def write(self, content):
        self.source.write_text(content, encoding="utf-8")

    def test_line_shifts_and_non_contract_notes_are_allowed(self):
        self.doc.write_text(DOC.replace("notes", "current evidence"), encoding="utf-8")
        self.write("// added context\n\n" + CODE.replace("fun retain", "// why\nfun retain"))
        self.assertEqual((10, 2, 1), verify(self.root, "HEAD"))

    def test_permanent_edits_lost_rows_and_duplicate_ids_fail(self):
        for content in [DOC.replace("protected", "changed"), DOC.replace("L-04", "L-05"),
                        DOC.replace("| L-08 | protected rule |\n", "")]:
            with self.subTest(content=content), self.assertRaisesRegex(ValueError, DOCUMENT):
                self.doc.write_text(content, encoding="utf-8")
                verify(self.root, "HEAD")

    def test_lost_moved_relabelled_and_detached_markers_fail(self):
        for change in [CODE.replace(FIRST, ""), CODE.replace(FIRST, SECOND),
                       CODE.replace("L-01", "L-03"), CODE.replace("L-01", "L-99"),
                       CODE.replace("[L-10]", "L-10"), CODE.replace("= 300", "= 60"),
                       SECOND + "const val DEFAULT = 300\n" + FIRST + "fun retain() = true\n",
                       FIRST + "fun other() = true\n" + CODE[len(FIRST):], CODE + FIRST, ""]:
            with self.subTest(change=change), self.assertRaises(ValueError):
                self.write(change)
                verify(self.root, "HEAD")

    def test_move_to_another_file_cannot_preserve_a_marker(self):
        self.source.rename(self.source.with_name("Other.kt"))
        with self.assertRaisesRegex(ValueError, "L-01"):
            verify(self.root, "HEAD")

    def test_new_valid_reference_does_not_mask_malformed_untracked_source(self):
        path = self.source.with_name("新.kt")
        path.write_text(FIRST + "fun another() = true\n", encoding="utf-8")
        self.assertEqual((10, 3, 2), verify(self.root, "HEAD"))
        path.write_text("// @LOCKED-LOGIC [L-00]\nfun unknown() = 0\n", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "unknown"):
            verify(self.root, "HEAD")

    def test_one_of_two_identical_occurrences_cannot_disappear(self):
        self.write(CODE + FIRST + "fun retain() = true\n")
        self.git("commit", "-qam", "second occurrence")
        self.write(CODE)
        with self.assertRaisesRegex(ValueError, "L-01"):
            verify(self.root, "HEAD")

    def test_index_and_explicit_commit_ignore_unstaged_repairs(self):
        self.write(CODE.replace(FIRST, ""))
        self.git("add", ".")
        self.write(CODE)
        self.assertEqual((10, 2, 1), verify(self.root, "HEAD"))
        with self.assertRaisesRegex(ValueError, "L-01"):
            verify(self.root, "HEAD", staged=True)
        self.git("commit", "-qm", "lost marker")
        with self.assertRaisesRegex(ValueError, "L-01"):
            verify(self.root, "HEAD^", head="HEAD")

    def test_missing_baseline_or_contract_file_fails_closed(self):
        with self.assertRaises(subprocess.CalledProcessError):
            verify(self.root, "missing-commit")
        self.doc.unlink()
        with self.assertRaises(FileNotFoundError):
            verify(self.root, "HEAD")


if __name__ == "__main__":
    unittest.main()
