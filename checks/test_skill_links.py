"""Keep the lightweight navigation usable when Android sources move."""

from pathlib import Path
import re
import unittest


ROOT = Path(__file__).resolve().parents[1]
GUIDES = ROOT / ".agents/skills"
MAIN = ROOT / "app/src/main/java/com/jiacimu/lulu"
TEST = ROOT / "app/src/test/java"


class SkillLinksTest(unittest.TestCase):
    def test_guides_are_discoverable_in_both_directions(self):
        entry = (ROOT / "AGENTS.md").read_text(encoding="utf-8")
        linked = set(re.findall(r"\((\.agents/skills/lulu-[\w-]+/SKILL\.md)\)", entry))
        found = {p.relative_to(ROOT).as_posix() for p in GUIDES.glob("lulu-*/SKILL.md")}
        self.assertTrue(found)
        self.assertEqual(linked, found)
        for path in found:
            guide = ROOT / path
            text = guide.read_text(encoding="utf-8")
            self.assertTrue(text.startswith(f"---\nname: {guide.parent.name}\n"), path)
            self.assertIn("../../../LOGIC_CONTRACTS.md", text, path)

    def test_guide_paths_and_selected_test_classes_exist(self):
        for guide in GUIDES.glob("lulu-*/SKILL.md"):
            text = guide.read_text(encoding="utf-8")
            for file in re.findall(r"`([\w./-]+\.kt)`", text):
                self.assertTrue((MAIN / file).is_file(), f"{guide}: {file}")
            for name in re.findall(r"--tests ['\"]([\w.]+)['\"]", text):
                source = TEST / (name.replace(".", "/") + ".kt")
                self.assertTrue(source.is_file(), f"{guide}: {name}")
                package, cls = name.rsplit(".", 1)
                code = source.read_text(encoding="utf-8")
                self.assertRegex(code, rf"(?m)^package {re.escape(package)}\b")
                self.assertRegex(code, rf"\bclass\s+{re.escape(cls)}\b")

    def test_relative_links_resolve(self):
        pages = ["AGENTS.md", "ARCHITECTURE.md", "ROADMAP.md", "VERIFICATION.md"]
        for page in [*(ROOT / name for name in pages), *GUIDES.glob("lulu-*/*.md")]:
            for target in re.findall(r"\]\(([^)#]+)(?:#[^)]*)?\)", page.read_text(encoding="utf-8")):
                if "://" not in target:
                    self.assertTrue((page.parent / target).exists(), f"{page}: {target}")


if __name__ == "__main__":
    unittest.main()
