"""Flash preflight and transfer tests with no real serial port."""

import os
import struct
import sys
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import btf  # noqa: E402
import flash  # noqa: E402


def image(sp=0x20018000, reset=btf.APP_BASE + 0x801):
    data = bytearray(0x1000)
    struct.pack_into("<II", data, 0, sp, reset)
    for offset in (btf.MODEL_OFF, btf.MODEL_OFF_BOOT):
        data[offset:offset + len(btf.MODEL_TAG)] = btf.MODEL_TAG
    return data


class FlashSafety(unittest.TestCase):
    def test_stack_must_fit_installed_sram_and_be_aligned(self):
        for sp in (0x20000000, 0x20018008, 0x20001004, 0xA0001000):
            with self.subTest(sp=hex(sp)):
                self.assertTrue(btf.check_image(image(sp=sp)))

    def test_reset_must_be_thumb_in_application_and_both_model_tags_must_match(self):
        for reset in (btf.APP_BASE - 1, btf.APP_BASE + 0x800, 0x20000001):
            self.assertTrue(btf.check_image(image(reset=reset)))
        for offset in (btf.MODEL_OFF, btf.MODEL_OFF_BOOT):
            wrong = image()
            wrong[offset] ^= 1
            self.assertTrue(btf.check_image(wrong))

    def test_wrong_command_ack_is_not_a_data_ack(self):
        port = Mock()
        with patch.object(flash, "read_reply", return_value=(flash.CMD_HELLO, flash.ACK)):
            self.assertIsNone(flash.command(port, flash.CMD_DATA, tries=2))
        self.assertEqual(port.write.call_count, 2)

    def test_final_wire_range_accounts_for_padding_and_key_block(self):
        self.assertEqual(len(flash.wire_blocks(bytes(3072), 2048)), 3)
        for data, limit in ((bytes(3073), 2048), (bytes(2048), 2048),
                            (bytes(3072), btf.MCU_END - btf.APP_BASE + 1)):
            with self.assertRaisesRegex(ValueError, "allowed MCU application range"):
                flash.wire_blocks(data, limit)

    def test_bad_handshake_stops_before_data(self):
        data = btf.pack(image())
        for refused in (flash.CMD_HELLO, flash.CMD_MODEL, flash.CMD_COUNT):
            with self.subTest(cmd=refused), patch.object(flash, "command") as command:
                command.side_effect = lambda port, cmd, *args, **kw: None if cmd == refused else flash.ACK
                with self.assertRaisesRegex(SystemExit, "no reply"):
                    flash.send_image(Mock(), data, flash.wire_blocks(data))
                self.assertNotIn(flash.CMD_DATA, [call.args[1] for call in command.call_args_list])

    def test_end_must_be_acknowledged_before_spi_update(self):
        data = btf.pack(image())
        for response in (None, 0x15):
            with self.subTest(response=response), patch.object(flash, "command") as command:
                command.side_effect = lambda port, cmd, *args, **kw: response if cmd == flash.CMD_END else flash.ACK
                with self.assertRaisesRegex(SystemExit, "no SPI parts have been sent"):
                    flash.send_image(Mock(), data, flash.wire_blocks(data))
                finish = [call for call in command.call_args_list if call.args[1] == flash.CMD_END]
                self.assertEqual(len(finish), 1)
                self.assertEqual(finish[0].kwargs["tries"], 1)
