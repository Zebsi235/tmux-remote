#!/usr/bin/env python3
"""Checks of the host hook without tmux or Claude: python3 tools/host/test_tmuxremote_voice.py"""
import os
import sys
import tempfile
import threading
import time
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import tmuxremote_voice as v  # noqa: E402


class Append(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        v.LOG = os.path.join(self.dir.name, "say.log")

    def tearDown(self):
        self.dir.cleanup()

    def test_rotation_keeps_the_new_line_under_a_new_file_id(self):
        for i in range(401):
            v.append("$1", f"line {i}")
        before = os.stat(v.LOG).st_ino
        v.append("$1", "the new reply")
        lines = open(v.LOG, encoding="utf-8").read().splitlines()
        self.assertEqual(len(lines), v.KEEP_LINES + 1)
        self.assertTrue(lines[-1].endswith("\t$1\tthe new reply"))
        self.assertNotEqual(before, os.stat(v.LOG).st_ino)

    def test_lines_stay_one_line(self):
        v.append("$1", "a\tb\nc")
        self.assertEqual(open(v.LOG, encoding="utf-8").read().split("\t", 2)[2], "a b c\n")

    def test_parallel_writers_lose_nothing(self):
        def write(n):
            for i in range(150):
                v.append("$%d" % n, f"w{n} {i}")
        threads = [threading.Thread(target=write, args=(n,)) for n in range(4)]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        lines = open(v.LOG, encoding="utf-8").read().splitlines()
        self.assertTrue(all(len(line.split("\t")) == 3 for line in lines))
        # 600 writes with rotation at 400: the last ones of every writer are there.
        for n in range(4):
            self.assertIn(f"w{n} 149", "\n".join(lines))


class Session(unittest.TestCase):
    def setUp(self):
        self.saved = (v.tmux, os.environ.pop("TMUX_PANE", None))

    def tearDown(self):
        v.tmux = self.saved[0]
        if self.saved[1] is not None:
            os.environ["TMUX_PANE"] = self.saved[1]

    def test_outside_tmux_only_a_single_listened_session_counts(self):
        now = int(time.time())
        v.tmux = lambda *a: f"$1 {now}\n$2 {now - 5}\n$3"
        self.assertEqual(v.session_id(), "")  # two are listened to: no guess
        v.tmux = lambda *a: f"$1 {now - 999}\n$2 {now - 5}\n$3"
        self.assertEqual(v.session_id(), "$2")


if __name__ == "__main__":
    unittest.main()
