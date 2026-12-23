"""The radio keeps the glyph records but stores name pixels on SPI."""
import contextlib
import io
import runpy
import sys
import unittest
from pathlib import Path
from unittest.mock import Mock, patch


class NameFontSizeTest(unittest.TestCase):
    def test_name_pixels_do_not_count_against_radio_flash(self):
        script = Path(__file__).resolve().parents[1] / "mkassets.py"
        with patch.object(sys, "path", sys.path.copy()), patch.dict(sys.modules, {"PIL": Mock()}):
            main = runpy.run_path(str(script))["main"]
        font = Mock(glyphs={1: None}, bits_len=1024)
        font.rust_source.return_value = ""
        font.code_runs.return_value = [(1, 1)]
        font.size_bytes.return_value = 1031
        output = io.StringIO()
        with patch.dict(main.__globals__, Font=Mock(return_value=font), MASK_LIST=[],
                        FONT_LIST=[("name_26", "", 26, "", False, "")], DRAWN_IN=()), \
                patch("builtins.open", unittest.mock.mock_open()), contextlib.redirect_stdout(output):
            main()
        self.assertIn("0.0 KB", output.getvalue())
        self.assertIn("1024 bytes on SPI", output.getvalue())
