#!/usr/bin/env python3
"""Unit tests for app.branch_detect.detect. stdlib unittest only."""
import os
import tempfile
import unittest

os.environ.setdefault("RELAY_STATE_DIR", os.path.join(tempfile.mkdtemp(), "state"))

from app.branch_detect import detect  # noqa: E402


class BranchDetectTest(unittest.TestCase):
    def test_progress_short(self):
        branch, _ = detect("how's it going", has_pending_question=False)
        self.assertEqual(branch, "progress")

    def test_progress_with_new_request_is_task(self):
        branch, _ = detect(
            "how's it going, also make a report when you're done",
            has_pending_question=False,
        )
        self.assertEqual(branch, "task")

    def test_raw_with_word(self):
        branch, _ = detect("read me the original text", has_pending_question=False)
        self.assertEqual(branch, "raw")

    def test_raw_short_phrase(self):
        branch, _ = detect("say that again", has_pending_question=False)
        self.assertEqual(branch, "raw")

    def test_default_is_task(self):
        branch, _ = detect("add a login page to the app", has_pending_question=False)
        self.assertEqual(branch, "task")

    def test_pending_question_forces_task(self):
        branch, _ = detect("how's it going", has_pending_question=True)
        self.assertEqual(branch, "task")

    def test_pending_question_raw_exception(self):
        branch, _ = detect("read the original", has_pending_question=True)
        self.assertEqual(branch, "raw")


if __name__ == "__main__":
    unittest.main()
