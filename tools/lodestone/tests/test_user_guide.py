"""docs/lodestone/USER-GUIDE.md names real tools and real options, and keeps to the house rules.

    python3 -m unittest discover -s tools/lodestone/tests -p 'test_user_guide.py'"""
import os
import re
import subprocess
import sys
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))))
GUIDE = os.path.join(ROOT, "docs", "lodestone", "USER-GUIDE.md")
TOOL = re.compile(r"\b(tools/(?:lodestone/)?[\w-]+\.(?:py|sh))\b")
FLAG = re.compile(r"(?<![\w-])(--[a-z][\w-]*)")


def text():
    with open(GUIDE, encoding="utf-8") as handle:
        return handle.read()


def commands():
    """Logical command lines from the fenced code blocks, continuation lines joined."""
    out = []
    for block in re.findall(r"```sh\n(.*?)```", text(), re.S):
        out.extend(line.strip() for line in block.replace("\\\n", " ").splitlines() if line.strip())
    return out


class UserGuide(unittest.TestCase):
    def test_every_named_tool_exists(self):
        names = set(TOOL.findall(text()))
        self.assertTrue(names)
        for name in names:
            self.assertTrue(os.path.isfile(os.path.join(ROOT, name)), name)

    def test_every_flag_is_in_the_tools_help(self):
        checked = 0
        for line in commands():
            tools = [t for t in TOOL.findall(line) if t.endswith(".py")]
            if not tools:
                continue
            tool = tools[0]
            help_text = subprocess.run([sys.executable, "-B", os.path.join(ROOT, tool), "--help"], stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                       text=True, cwd=os.path.dirname(os.path.join(ROOT, tool))).stdout
            self.assertTrue(help_text.strip(), tool)
            for flag in FLAG.findall(line):
                self.assertIn(flag, help_text, f"{flag} not in {tool} --help")
                checked += 1
        self.assertGreater(checked, 5)

    def test_ordinary_flash_commands_have_backup(self):
        for line in commands():
            if "tools/flash.py" not in line or "--stock-btf" in line or "--bootstrap-recovery" in line:
                continue
            self.assertIn("--backup", line)

    def test_linked_files_exist(self):
        for target in re.findall(r"\]\((?!http)([^)#]+)(?:#[^)]*)?\)", text()):
            self.assertTrue(os.path.exists(os.path.join(os.path.dirname(GUIDE), target)), target)

    def test_house_rules(self):
        body = text()
        self.assertNotIn(chr(0x2014), body)
        self.assertNotIn(chr(0x2013), body)
        self.assertIsNone(re.search(r"\b\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3}\b(?<!0\.1\.0)", body.replace("0.1.0", "")))
        self.assertIsNone(re.search(r"[\w.]+@[\w.]+", body))
        self.assertNotIn("/home/", body)


if __name__ == "__main__":
    unittest.main()
