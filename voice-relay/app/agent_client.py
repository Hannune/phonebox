import asyncio
import datetime

import httpx

from . import config
from . import state
from .logging_util import log_event

# The agent might be offline when we try to push a say, so we write it to the queue
# first and keep retrying until the agent returns 200. The whole queue is drained one
# item at a time, in order, so a later say never arrives before an earlier one.
_queue_lock = asyncio.Lock()


async def _post_say(item: dict):
    body = {
        "say": item["say"],
        "raw": item["raw"],
        "kind": item["kind"],
        "taskId": item["taskId"],
        "sayId": item["sayId"],
    }
    async with httpx.AsyncClient(timeout=10) as client:
        resp = await client.post(config.AGENT_SAY_URL, json=body)
        return resp.status_code, resp.text


async def _drain_queue() -> dict:
    """Delivers from the front of the queue, in order. If one fails, everything behind
    it waits rather than jumping ahead. Returns {sayId: (status_code, response_text)}
    for whatever was actually attempted this time."""
    attempted = {}
    async with _queue_lock:
        items = state.read_say_queue()
        if not items:
            return attempted
        changed = False
        remaining = []
        stop = False
        for item in items:
            if stop:
                remaining.append(item)
                continue
            item["attempts"] = item.get("attempts", 0) + 1
            item["lastAttemptAt"] = datetime.datetime.now().isoformat()
            try:
                status_code, response_text = await _post_say(item)
            except Exception as e:
                status_code, response_text = None, repr(e)
            attempted[item["sayId"]] = (status_code, response_text)
            log_event(
                "agent_say_attempt",
                sayId=item["sayId"],
                taskId=item["taskId"],
                kind=item["kind"],
                attempt=item["attempts"],
                url=config.AGENT_SAY_URL,
                status_code=status_code,
                response=(response_text or "")[:2000],
            )
            changed = True
            if status_code == 200:
                continue  # delivered -> drop from the queue, keep going with the rest
            if item["attempts"] >= config.SAY_MAX_RETRIES:
                log_event(
                    "agent_say_gave_up",
                    sayId=item["sayId"],
                    taskId=item["taskId"],
                    attempts=item["attempts"],
                )
                continue  # give up on this one too, so it doesn't block everything behind it
            remaining.append(item)
            stop = True  # something is still undelivered, so don't send anything behind it yet
        if changed:
            state.write_say_queue(remaining)
    return attempted


async def retry_loop():
    """Runs in the background, periodically re-draining the queue (e.g. once the agent
    comes back online)."""
    while True:
        await asyncio.sleep(config.SAY_RETRY_INTERVAL_SECONDS)
        try:
            await _drain_queue()
        except Exception as e:
            log_event("agent_say_retry_loop_error", error=repr(e))


async def push_say(say: str, raw: str, kind: str, task_id: str):
    """Writes the say to the queue file first, then tries to deliver it once right
    away. If that attempt doesn't reach it, retry_loop keeps trying until the agent
    accepts it."""
    if not say:
        # The agent rejects an empty say with 400, which would otherwise make this
        # delivery disappear silently instead of just sounding unhelpful.
        say = "Done, but I have nothing to say about it."
    say_id = state.enqueue_say(say, raw, kind, task_id)
    results = await _drain_queue()
    if say_id in results:
        return results[say_id]
    # this drain didn't get to this item yet (something ahead of it was still undelivered)
    log_event("agent_say_queued_not_attempted", sayId=say_id, taskId=task_id, kind=kind)
    return None, "queued (an earlier undelivered item is ahead of it in the queue)"


# Same reasoning as the say queue above, but for task-button/typed-chat answers,
# delivered to the agent's /api/chat/say (AGENT_CHAT_SAY_URL) instead.
_chat_queue_lock = asyncio.Lock()


async def _post_chat_say(item: dict):
    body = {
        "text": item["text"],
        "kind": item["kind"],
        "taskKey": item["taskKey"],
        "ok": item["ok"],
        "workspace": item["workspace"],
    }
    async with httpx.AsyncClient(timeout=10) as client:
        resp = await client.post(config.AGENT_CHAT_SAY_URL, json=body)
        return resp.status_code, resp.text


async def _drain_chat_queue() -> dict:
    attempted = {}
    async with _chat_queue_lock:
        items = state.read_chat_say_queue()
        if not items:
            return attempted
        changed = False
        remaining = []
        stop = False
        for item in items:
            if stop:
                remaining.append(item)
                continue
            item["attempts"] = item.get("attempts", 0) + 1
            item["lastAttemptAt"] = datetime.datetime.now().isoformat()
            try:
                status_code, response_text = await _post_chat_say(item)
            except Exception as e:
                status_code, response_text = None, repr(e)
            attempted[item["sayId"]] = (status_code, response_text)
            log_event(
                "agent_chat_say_attempt",
                sayId=item["sayId"],
                taskKey=item["taskKey"],
                kind=item["kind"],
                attempt=item["attempts"],
                url=config.AGENT_CHAT_SAY_URL,
                status_code=status_code,
                response=(response_text or "")[:2000],
            )
            changed = True
            if status_code == 200:
                continue
            if item["attempts"] >= config.SAY_MAX_RETRIES:
                log_event(
                    "agent_chat_say_gave_up",
                    sayId=item["sayId"],
                    taskKey=item["taskKey"],
                    attempts=item["attempts"],
                )
                continue
            remaining.append(item)
            stop = True
        if changed:
            state.write_chat_say_queue(remaining)
    return attempted


async def chat_retry_loop():
    """Same as retry_loop, for the chat-say queue."""
    while True:
        await asyncio.sleep(config.SAY_RETRY_INTERVAL_SECONDS)
        try:
            await _drain_chat_queue()
        except Exception as e:
            log_event("agent_chat_say_retry_loop_error", error=repr(e))


async def push_chat_say(text: str, kind: str, task_key: str, ok: bool, workspace: str):
    """Writes the answer to the chat-say queue first, then tries to deliver it once
    right away; chat_retry_loop keeps trying until the agent accepts it."""
    if not text:
        text = "Done, but I have nothing to say about it."
    say_id = state.enqueue_chat_say(text, kind, task_key, ok, workspace)
    results = await _drain_chat_queue()
    if say_id in results:
        return results[say_id]
    log_event("agent_chat_say_queued_not_attempted", sayId=say_id, taskKey=task_key, kind=kind)
    return None, "queued (an earlier undelivered item is ahead of it in the queue)"
