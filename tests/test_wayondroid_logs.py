"""Mock the complete ADB boundary. Does not contact an Android device."""
import unittest
from unittest.mock import patch
from tools import wayondroid_logs as logs

INSTANCE = "ec4f09e1-1c34-4705-8ac4-659730f05adc"


class LogTests(unittest.TestCase):
    @patch.object(logs, "shell", return_value="0")
    def test_root_stops_before_app_access_or_daemon_changes(self, shell):
        for target in (("-d",), ("-s", "127.0.0.1:43210")):
            for capture in (logs.collect, logs.zygote_report):
                shell.reset_mock()
                with patch.object(logs, "ADB_TARGET", target), self.assertRaises(RuntimeError) as error:
                    capture()
                self.assertIn("UID 0", str(error.exception))
                self.assertIn("adb " + " ".join(target) + " unroot", str(error.exception))
                shell.assert_called_once_with("/system/bin/id", "-u")

    @patch.object(logs, "shell")
    def test_other_unexpected_uids_still_stop_without_revealing_output(self, shell):
        for value in ("1000", "10004", "", "2000\nprivate", "0\n2000"):
            shell.reset_mock()
            shell.return_value = value
            with self.assertRaisesRegex(RuntimeError, "Expected ADB shell UID 2000") as caught:
                logs.zygote_report()
            self.assertNotIn("private", str(caught.exception))
            self.assertNotIn(" unroot", str(caught.exception))
            shell.assert_called_once_with("/system/bin/id", "-u")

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

    @patch.object(logs, "shell")
    def test_live_capture_uses_only_guest_logcat(self, shell):
        install = "/data/app/~~stub==/" + logs.PACKAGE + "-abc_DEF-123=="
        shell.side_effect = [
            "2000", "10432", INSTANCE, "system.img\nvendor.img",
            "package:" + install + "/base.apk",
            "exit=0\n12-29 02:01:04.001 77 77 F DEBUG : Abort message: 'sample assertion'",
            "exit=0\n12-29 02:01:04.002 54 54 F libc : Fatal signal 6 (SIGABRT)",
            RuntimeError("no tombstones"), "init: Service 'zygote' (pid 54) received signal 6\0",
        ]
        report = logs.zygote_report()
        for text in ["sample assertion", "SIGABRT", "received signal 6"]:
            self.assertIn(text, report)
        self.assertNotIn(INSTANCE, report)
        calls = [c.args for c in shell.call_args_list if "/system/bin/logcat" in c.args]
        self.assertEqual(len(calls), 2)
        for command in calls:
            self.assertEqual(command[:9], (
                "run-as", logs.PACKAGE, install + "/lib/arm64/libvine_helper.so", "--send",
                "files/rootless.sock", "exec", INSTANCE, "8000", "/system/bin/logcat"))
            self.assertIn("-d", command)
            self.assertIn("-t", command)
        self.assertIn("crash", calls[0])
        self.assertIn("system", calls[1])
        self.assertTrue(all(c.args[0] in ("/system/bin/id", "pm", "run-as") for c in shell.call_args_list))

    @patch.object(logs, "shell")
    def test_stopped_instance_falls_back_to_saved_zygote_only(self, shell):
        shell.side_effect = [
            "2000", "10432", INSTANCE, "system.img",
            "package:/data/app/" + logs.PACKAGE + "-stub/base.apk",
            RuntimeError("stopped"), "exit=-1\n",
            "tombstone_02.pb\n../bad\ntombstone_02\ntombstone_01",
            "Cmdline: different\nAbort message: wrong process",
            "Cmdline: zygote64\nAbort message: test@example.com\nmemory map dump",
            RuntimeError("no kmsg"),
        ]
        report = logs.zygote_report()
        self.assertIn("earlier attempt", report)
        self.assertIn("Abort message: [email]", report)
        for value in ["wrong process", "memory map dump", "test@example.com"]:
            self.assertNotIn(value, report)
        for call in shell.call_args_list:
            self.assertNotIn("../bad", str(call))

    @patch.object(logs, "shell")
    def test_reject_unexpected_package_paths(self, shell):
        for folder in ["/data/local/tmp", "/data/app/other-app", "/data/app/" + logs.PACKAGE + "-x;test"]:
            shell.return_value = "package:" + folder + "/base.apk"
            with self.assertRaises(RuntimeError):
                logs.arm64_helper()

    def test_preserves_reason_before_long_thread_dump(self):
        sample = [
            "12-29 02:01:04.001 2 2 W init: unrelated",
            "12-29 02:01:04.005 3 3 E art: early cause",
            "12-29 02:01:04.010 3 3 F art: Check failed: condition",
        ] + ["12-29 02:01:04.011 3 3 F art: thread dump"] * 300
        lines = logs.crash_lines(sample)
        self.assertIn(sample[1], lines)
        self.assertIn(sample[2], lines)
        self.assertNotIn(sample[0], lines)
        self.assertLess(len(lines), 30)

    @patch.object(logs.subprocess, "run")
    @patch("builtins.input", side_effect=["43210", "54321"])
    def test_termux_only_pairs_to_local_ports(self, prompt, run):
        self.assertEqual(logs.connect_phone(), ("-s", "127.0.0.1:54321"))
        self.assertEqual(run.call_args_list[0].args[0], ["adb", "pair", "127.0.0.1:43210"])
        self.assertEqual(run.call_args_list[1].args[0], ["adb", "connect", "127.0.0.1:54321"])
        for invalid in ["0", "65536", "123456", "-1", "192.0.2.4:5000", "", "a"]:
            with self.assertRaises(ValueError):
                logs.loopback(invalid)

    @patch("builtins.print")
    @patch.object(logs.subprocess, "run")
    @patch("builtins.input", side_effect=[
        "012345", "192.0.2.4", "192.0.2.4:43210", "123456", "192.0.2.4:54321",
    ])
    def test_recover_from_code_and_ip_alone_without_restarting(self, prompt, run, output):
        self.assertEqual(logs.connect_phone(), ("-s", "127.0.0.1:54321"))
        self.assertEqual([c.args[0] for c in run.call_args_list], [
            ["adb", "pair", "127.0.0.1:43210"], ["adb", "connect", "127.0.0.1:54321"]])
        self.assertEqual(prompt.call_count, 5)
        self.assertNotIn("012345", str(output.call_args_list))
        self.assertNotIn("123456", str(output.call_args_list))

    @patch.object(logs.subprocess, "run")
    @patch("builtins.input", side_effect=["", "badhost:1234", "192.0.2.4:0", "[::1]:54321"])
    def test_paired_skip_and_retry_main_page(self, prompt, run):
        self.assertEqual(logs.connect_phone(), ("-s", "127.0.0.1:54321"))
        run.assert_called_once_with(["adb", "connect", "127.0.0.1:54321"], check=True, timeout=20)

    @patch.object(logs.subprocess, "run")
    @patch("builtins.input", side_effect=["43210", "43211", "54321"])
    def test_new_pairing_port_after_failed_adb_pair(self, prompt, run):
        run.side_effect = [logs.subprocess.CalledProcessError(1, "adb"), None, None]
        self.assertEqual(logs.connect_phone(), ("-s", "127.0.0.1:54321"))
        self.assertEqual(run.call_args_list[1].args[0], ["adb", "pair", "127.0.0.1:43211"])
