#!/usr/bin/env python3
"""Unit test for app.main._speakable_workspace. stdlib unittest only."""
import json
import os
import tempfile
import unittest

_tmp_dir = tempfile.mkdtemp(prefix="voice-relay-test-")
os.environ.setdefault("RELAY_STATE_DIR", os.path.join(_tmp_dir, "state"))
_config_path = os.path.join(_tmp_dir, "config.json")
with open(_config_path, "w", encoding="utf-8") as f:
    json.dump(
        {
            "workspaces": [
                {"path": "/home/you/projects/my-app", "label": "my app"},
                {"path": "/home/you/projects/notes", "label": "notes"},
            ]
        },
        f,
    )
os.environ.setdefault("RELAY_CONFIG_FILE", _config_path)

from app.main import _speakable_workspace  # noqa: E402


class SpeakableWorkspaceTest(unittest.TestCase):
    def test_known_workspace(self):
        self.assertEqual(_speakable_workspace("/home/you/projects/my-app"), "my app")

    def test_known_with_trailing_slash(self):
        self.assertEqual(_speakable_workspace("/home/you/projects/my-app/"), "my app")

    def test_unknown_uses_basename(self):
        self.assertEqual(
            _speakable_workspace("/home/you/projects/other-app"), "other-app"
        )

    def test_container_path_uses_basename(self):
        self.assertEqual(_speakable_workspace("/app"), "app")

    def test_empty_is_fallback(self):
        self.assertEqual(_speakable_workspace(""), "that task")


if __name__ == "__main__":
    unittest.main()
