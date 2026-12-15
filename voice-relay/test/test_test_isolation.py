#!/usr/bin/env python3
"""Tests for the guards that keep a test run from touching production state.

test_blocks_test_against_prod_state runs app.config in a subprocess (it exits the
process at import time when the guard trips, so it can't be imported in-process without
killing the test runner). The rest import normally.
"""
import os
import subprocess
import sys
import tempfile
import unittest

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


class BlocksTestAgainstProdStateTest(unittest.TestCase):
    def test_same_dir_is_blocked(self):
        prod_dir = os.path.join(tempfile.mkdtemp(), "prod-state")
        env = dict(os.environ)
        env["VOICE_RELAY_TEST"] = "1"
        env["RELAY_PROD_STATE_DIR"] = prod_dir
        env["RELAY_STATE_DIR"] = prod_dir
        result = subprocess.run(
            [sys.executable, "-c", "import app.config"],
            cwd=_REPO_ROOT,
            env=env,
            capture_output=True,
            text=True,
        )
        self.assertEqual(result.returncode, 1)

    def test_subdir_is_blocked(self):
        prod_dir = os.path.join(tempfile.mkdtemp(), "prod-state")
        env = dict(os.environ)
        env["VOICE_RELAY_TEST"] = "1"
        env["RELAY_PROD_STATE_DIR"] = prod_dir
        env["RELAY_STATE_DIR"] = os.path.join(prod_dir, "nested")
        result = subprocess.run(
            [sys.executable, "-c", "import app.config"],
            cwd=_REPO_ROOT,
            env=env,
            capture_output=True,
            text=True,
        )
        self.assertEqual(result.returncode, 1)

    def test_separate_dir_is_allowed(self):
        prod_dir = os.path.join(tempfile.mkdtemp(), "prod-state")
        test_dir = os.path.join(tempfile.mkdtemp(), "test-state")
        env = dict(os.environ)
        env["VOICE_RELAY_TEST"] = "1"
        env["RELAY_PROD_STATE_DIR"] = prod_dir
        env["RELAY_STATE_DIR"] = test_dir
        result = subprocess.run(
            [sys.executable, "-c", "import app.config"],
            cwd=_REPO_ROOT,
            env=env,
            capture_output=True,
            text=True,
        )
        self.assertEqual(result.returncode, 0)


os.environ.setdefault("RELAY_STATE_DIR", os.path.join(tempfile.mkdtemp(), "state"))
os.environ.setdefault("RELAY_LOG_DIR", os.path.join(tempfile.mkdtemp(), "logs"))
from app.claude_runner import _check_prompt_for_prod_leak  # noqa: E402
from app import config  # noqa: E402


class PromptProdLeakTest(unittest.TestCase):
    def test_clean_prompt_is_allowed(self):
        self.assertFalse(_check_prompt_for_prod_leak("do some work in /workspaces/my-app"))

    def test_prod_path_in_prompt_is_blocked(self):
        leaking = f"please look at {config.PROD_STATE_DIR}/tasks.jsonl"
        self.assertTrue(_check_prompt_for_prod_leak(leaking))


if __name__ == "__main__":
    unittest.main()
