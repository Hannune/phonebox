#!/usr/bin/env python3
"""Unit tests for app.main._extract_spoken. stdlib unittest only."""
import os
import tempfile
import unittest

os.environ.setdefault("RELAY_STATE_DIR", os.path.join(tempfile.mkdtemp(), "state"))

from app.main import _extract_spoken  # noqa: E402


class ExtractSpokenTest(unittest.TestCase):
    def test_extracts_spoken_line(self):
        raw = "Changed app/main.py to add the route.\n\nSPOKEN: I added the new route and the tests pass."
        self.assertEqual(
            _extract_spoken(raw), "I added the new route and the tests pass."
        )

    def test_last_spoken_line_wins(self):
        raw = "SPOKEN: first draft\nmore work happened\nSPOKEN: final answer"
        self.assertEqual(_extract_spoken(raw), "final answer")

    def test_falls_back_to_first_sentences(self):
        raw = "All done. The tests pass. Extra detail nobody asked for."
        self.assertEqual(_extract_spoken(raw), "All done. The tests pass.")

    def test_empty_falls_back_to_default(self):
        self.assertEqual(_extract_spoken(""), "Done, but I have nothing to say about it.")


if __name__ == "__main__":
    unittest.main()
