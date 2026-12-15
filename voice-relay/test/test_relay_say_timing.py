#!/usr/bin/env python3
"""Tests for the "one answer only" timing behavior of POST /relay/say: it holds the
response open for the real answer, falls back to a single placeholder sentence if
that takes too long (with the real answer pushed later instead), and never delivers
the same answer twice even if the wait and the pipeline finish at the same moment or
the caller is gone.

Like test_relay_say_integration.py, this uses test/fake_claude.py instead of the real
claude CLI and a throwaway state dir.
"""
import asyncio
import http.server
import json
import os
import tempfile
import threading
import time
import unittest

_tmp_dir = tempfile.mkdtemp(prefix="voice-relay-timing-itest-")
_state_dir = os.path.join(_tmp_dir, "state")
_intake_workspace = os.path.join(_tmp_dir, "workspace")
os.makedirs(_intake_workspace, exist_ok=True)

_worker_response_path = os.path.join(_tmp_dir, "worker_response.txt")
with open(_worker_response_path, "w", encoding="utf-8") as f:
    f.write("Added the feature and ran the tests.\nSPOKEN: All done, tests pass.")

_intake_response_path = os.path.join(_tmp_dir, "intake_response.json")
with open(_intake_response_path, "w", encoding="utf-8") as f:
    json.dump(
        {
            "workspace": _intake_workspace,
            "action": "new",
            "prompt": "add the feature",
            "askBoss": "",
        },
        f,
    )

_pushes: list[dict] = []
_pushes_lock = threading.Lock()


class _CapturingPushHandler(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        length = int(self.headers.get("Content-Length", "0"))
        body = json.loads(self.rfile.read(length) or b"{}")
        with _pushes_lock:
            _pushes.append(body)
        self.send_response(200)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def log_message(self, *args):  # silence the default stderr access log
        pass


_push_server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _CapturingPushHandler)
_push_server_thread = threading.Thread(target=_push_server.serve_forever, daemon=True)
_push_server_thread.start()

os.environ["RELAY_STATE_DIR"] = _state_dir
os.environ["RELAY_LOG_DIR"] = os.path.join(_tmp_dir, "logs")
os.environ["INTAKE_WORKSPACE"] = _intake_workspace
os.environ["CLAUDE_BIN"] = os.path.join(os.path.dirname(__file__), "fake_claude.py")
os.environ["FAKE_WORKER_RESPONSE_FILE"] = _worker_response_path
os.environ["FAKE_INTAKE_RESPONSE_FILE"] = _intake_response_path
os.environ["AGENT_SAY_URL"] = f"http://127.0.0.1:{_push_server.server_port}/push"
os.environ["RELAY_WORKER_TIMEOUT_SECONDS"] = "30"

from fastapi.testclient import TestClient  # noqa: E402

from app import main as app_main  # noqa: E402
from app.main import app  # noqa: E402
from app import agent_client  # noqa: E402
from app import state  # noqa: E402


def _wait_until(predicate, timeout=10, interval=0.05):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if predicate():
            return True
        time.sleep(interval)
    return predicate()


class RelaySayTimeoutFallbackTest(unittest.TestCase):
    """The pipeline takes longer than the wait: the response gets the one-time
    placeholder, and the real answer follows later via a single push."""

    def setUp(self):
        self._orig_wait_seconds = app_main.RELAY_SAY_WAIT_SECONDS
        app_main.RELAY_SAY_WAIT_SECONDS = 0.3
        os.environ["FAKE_WORKER_SLEEP_SECONDS"] = "1.5"
        with _pushes_lock:
            _pushes.clear()

    def tearDown(self):
        app_main.RELAY_SAY_WAIT_SECONDS = self._orig_wait_seconds
        del os.environ["FAKE_WORKER_SLEEP_SECONDS"]

    def test_timeout_then_single_push(self):
        with TestClient(app) as client:
            resp = client.post("/relay/say", json={"text": "please add a login page"})
            self.assertEqual(resp.status_code, 200)
            body = resp.json()
            self.assertEqual(body["ack"], app_main.STILL_WORKING_ACK)
            self.assertNotIn("ackKey", body)
            task_id = body["taskId"]

            self.assertTrue(_wait_until(lambda: len(_pushes) >= 1), _pushes)
            # exactly one push for this task, carrying the real answer
            matching = [p for p in _pushes if p["taskId"] == task_id]
            self.assertEqual(len(matching), 1, _pushes)
            self.assertEqual(matching[0]["say"], "All done, tests pass.")

            # give a moment to make sure no second push for the same task follows
            time.sleep(0.5)
            matching = [p for p in _pushes if p["taskId"] == task_id]
            self.assertEqual(len(matching), 1, _pushes)


class DeliverAnswerExactlyOnceTest(unittest.IsolatedAsyncioTestCase):
    """Unit-level test of the claim/deliver mechanism itself: whichever side (the
    still-open request, or a late push) gets there first wins, and the other side
    never also sends something, even when the wait timing out and the pipeline
    finishing overlap almost exactly."""

    async def test_overlapping_timeout_and_delivery_pick_exactly_one_channel(self):
        entry = app_main._new_pending_entry()
        app_main.RELAY_SAY_WAIT_SECONDS = 0.05
        pushed = []

        async def fake_push_say(say, raw, kind, task_id):
            pushed.append({"say": say, "raw": raw, "kind": kind, "taskId": task_id})
            return 200, "ok"

        async def deliver_at_about_the_same_time():
            await asyncio.sleep(0.05)
            await app_main._deliver_answer("t1", entry, say="real answer", raw="r", kind="done")

        orig_push_say = agent_client.push_say
        orig_wait_seconds = app_main.RELAY_SAY_WAIT_SECONDS
        agent_client.push_say = fake_push_say
        try:
            ack, _ = await asyncio.gather(
                app_main._wait_for_answer("t1", entry, _FakeRequest(disconnected=False)),
                deliver_at_about_the_same_time(),
            )
        finally:
            agent_client.push_say = orig_push_say
            app_main.RELAY_SAY_WAIT_SECONDS = orig_wait_seconds

        if ack == app_main.STILL_WORKING_ACK:
            # the wait gave up first: the pipeline's answer must still go out, as a
            # single push, not be dropped
            self.assertEqual(pushed, [{"say": "real answer", "raw": "r", "kind": "done", "taskId": "t1"}])
        else:
            # the overlap favored the still-open response: the answer went out as the
            # ack itself, and nothing was pushed in addition
            self.assertEqual(ack, "real answer")
            self.assertEqual(pushed, [])

    async def test_claimed_by_timeout_then_pipeline_pushes_once(self):
        """Simulates the request having already given up (as _wait_for_answer does on
        a real timeout) before the pipeline finishes."""
        entry = app_main._new_pending_entry()
        entry["claimed"] = True  # as if _wait_for_answer's timeout branch ran first

        pushed = []

        async def fake_push_say(say, raw, kind, task_id):
            pushed.append({"say": say, "raw": raw, "kind": kind, "taskId": task_id})
            return 200, "ok"

        orig_push_say = agent_client.push_say
        agent_client.push_say = fake_push_say
        try:
            await app_main._deliver_answer("t2", entry, say="late answer", raw="r", kind="done")
        finally:
            agent_client.push_say = orig_push_say

        self.assertEqual(len(pushed), 1)
        self.assertEqual(pushed[0]["say"], "late answer")
        self.assertFalse(entry["future"].done())


class _FakeRequest:
    def __init__(self, disconnected: bool):
        self._disconnected = disconnected

    async def is_disconnected(self) -> bool:
        return self._disconnected


class WaitForAnswerDisconnectTest(unittest.IsolatedAsyncioTestCase):
    """If the phone is gone by the time an answer would be returned, the answer goes
    out via push instead of silently vanishing with the discarded HTTP response."""

    async def test_disconnected_with_answer_ready_pushes_instead_of_returning(self):
        entry = app_main._new_pending_entry()
        entry["future"].set_result({"say": "the answer", "raw": "raw", "kind": "done"})
        entry["claimed"] = True

        pushed = []

        async def fake_push_say(say, raw, kind, task_id):
            pushed.append({"say": say, "raw": raw, "kind": kind, "taskId": task_id})
            return 200, "ok"

        orig_push_say = agent_client.push_say
        agent_client.push_say = fake_push_say
        try:
            result = await app_main._wait_for_answer("t3", entry, _FakeRequest(disconnected=True))
        finally:
            agent_client.push_say = orig_push_say

        self.assertEqual(result, "")
        self.assertEqual(len(pushed), 1)
        self.assertEqual(pushed[0]["say"], "the answer")

    async def test_disconnected_while_still_waiting_times_out_without_pushing_yet(self):
        entry = app_main._new_pending_entry()  # never resolved
        orig_wait_seconds = app_main.RELAY_SAY_WAIT_SECONDS
        app_main.RELAY_SAY_WAIT_SECONDS = 0.05
        pushed = []

        async def fake_push_say(say, raw, kind, task_id):
            pushed.append({"say": say, "raw": raw, "kind": kind, "taskId": task_id})
            return 200, "ok"

        orig_push_say = agent_client.push_say
        agent_client.push_say = fake_push_say
        try:
            result = await app_main._wait_for_answer("t4", entry, _FakeRequest(disconnected=True))
        finally:
            app_main.RELAY_SAY_WAIT_SECONDS = orig_wait_seconds
            agent_client.push_say = orig_push_say

        # disconnected + timed out: nothing to push yet, nothing useful to return either
        self.assertEqual(result, "")
        self.assertEqual(pushed, [])
        self.assertTrue(entry["claimed"])


if __name__ == "__main__":
    unittest.main()
