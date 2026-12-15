#!/usr/bin/env python3
"""Unit tests for app.question_detect.looks_like_question. stdlib unittest only."""
import os
import tempfile
import unittest

os.environ.setdefault("RELAY_STATE_DIR", os.path.join(tempfile.mkdtemp(), "state"))

from app.question_detect import looks_like_question  # noqa: E402


class QuestionDetectTest(unittest.TestCase):
    def test_question_mark(self):
        is_q, _ = looks_like_question("I finished the report. Should I email it to the team?")
        self.assertTrue(is_q)

    def test_suffix_without_question_mark(self):
        is_q, _ = looks_like_question("Done. Let me know which one you'd like to keep.")
        self.assertTrue(is_q)

    def test_plain_statement_is_not_a_question(self):
        is_q, _ = looks_like_question("Done. The report is saved in the output folder.")
        self.assertFalse(is_q)

    def test_empty_text(self):
        is_q, evidence = looks_like_question("")
        self.assertFalse(is_q)
        self.assertEqual(evidence, "")


if __name__ == "__main__":
    unittest.main()
