#!/usr/bin/env python3
"""Unit test for the empty-say guard in agent_client.push_say."""
import asyncio
import os
import tempfile
import unittest

os.environ.setdefault("RELAY_STATE_DIR", os.path.join(tempfile.mkdtemp(), "state"))
os.environ.setdefault("RELAY_LOG_DIR", os.path.join(tempfile.mkdtemp(), "logs"))
os.environ.setdefault("AGENT_SAY_URL", "http://127.0.0.1:1/unreachable")

from app import agent_client  # noqa: E402
from app import state  # noqa: E402


class PushSayEmptyGuardTest(unittest.TestCase):
    def test_empty_say_is_replaced_before_queueing(self):
        asyncio.run(agent_client.push_say(say="", raw="", kind="error", task_id="t1"))
        queued = [item for item in state.read_say_queue() if item["taskId"] == "t1"]
        self.assertEqual(len(queued), 1)
        self.assertEqual(queued[0]["say"], "Done, but I have nothing to say about it.")

    def test_non_empty_say_is_untouched(self):
        asyncio.run(agent_client.push_say(say="Hello.", raw="", kind="done", task_id="t2"))
        queued = [item for item in state.read_say_queue() if item["taskId"] == "t2"]
        self.assertEqual(len(queued), 1)
        self.assertEqual(queued[0]["say"], "Hello.")


if __name__ == "__main__":
    unittest.main()
