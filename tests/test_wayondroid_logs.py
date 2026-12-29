"""Mock the complete ADB boundary. Does not contact an Android device."""
import unittest
from unittest.mock import patch
from tools import wayondroid_logs as logs

INSTANCE = "ec4f09e1-1c34-4705-8ac4-659730f05adc"


class LogTests(unittest.TestCase):
    @patch.object(logs, "shell", return_value="0")
    def test_stops_on_unexpected_uid(self, shell):
        with self.assertRaises(RuntimeError):
            logs.collect()
        shell.assert_called_once_with("id", "-u")

    @patch.object(logs, "shell", side_effect=["2000", "10432", INSTANCE])
    def test_rejects_unknown_path(self, shell):
        with self.assertRaises(ValueError):
            logs.collect("../other")
        self.assertEqual(shell.call_count, 3)

    @patch.object(logs, "shell", side_effect=["2000", "10432", INSTANCE, "system.img\nramdisk.img"])
    def test_skips_legacy_instance(self, shell):
        with self.assertRaises(ValueError):
            logs.collect()
        self.assertEqual(shell.call_count, 4)

    @patch.object(logs, "shell")
    def test_read_only_tail_and_markers(self, shell):
        shell.side_effect = [
            "2000", "10432", INSTANCE, "system.img\nvendor.img", "ready", RuntimeError(),
            "test@example.org " + INSTANCE, "127.0.0.1", "init exited", "", "", RuntimeError(),
        ]
        report = logs.collect()
        self.assertIn("binderfs/ready present", report)
        self.assertIn("boot_completed missing or unreadable", report)
        self.assertIn("init exited", report)
        self.assertNotIn(INSTANCE, report)
        self.assertNotIn("example.org", report)
        self.assertNotIn("127.0.0.1", report)
        for call in shell.call_args_list[1:]:
            self.assertEqual(call.args[:2], ("run-as", logs.PACKAGE))
            self.assertIn(call.args[2], ("id", "ls", "tail"))
