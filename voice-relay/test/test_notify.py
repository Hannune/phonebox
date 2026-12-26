#!/usr/bin/env python3
"""Unit tests for app.notify. stdlib unittest only.

Regression test for a bug found during the task-button/typed-chat integration test
(2026-12-27): handle_auth_error/handle_pipeline_failure passed taskId both explicitly
and via **payload (which already has a "taskId" key), so log_event() raised
"got multiple values for keyword argument 'taskId'" every time either was called -
turning a reported spawn failure or auth error into an unrelated crash instead.
"""
import asyncio
import os
import tempfile
import unittest

_tmp_dir = tempfile.mkdtemp(prefix="voice-relay-test-")
os.environ.setdefault("RELAY_STATE_DIR", os.path.join(_tmp_dir, "state"))
os.environ.setdefault("RELAY_LOG_DIR", os.path.join(_tmp_dir, "logs"))
os.environ.setdefault("RELAY_CONFIG_FILE", os.path.join(_tmp_dir, "no-such-config.json"))
os.environ.setdefault("RELAY_WEBHOOK_URL", "")  # no webhook configured -> _post_webhook short-circuits, no network

from app import notify  # noqa: E402


class NotifyTest(unittest.TestCase):
    def test_handle_auth_error_does_not_raise(self):
        result = asyncio.run(notify.handle_auth_error("task-1", "please run /login"))
        self.assertFalse(result["sent"])  # no webhook configured

    def test_handle_pipeline_failure_does_not_raise(self):
        result = asyncio.run(notify.handle_pipeline_failure("task-2", "worker_spawn", "cwd missing"))
        self.assertFalse(result["sent"])


if __name__ == "__main__":
    unittest.main()
