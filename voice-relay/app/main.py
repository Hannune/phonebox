import asyncio
import datetime
import os
import re
import uuid

from fastapi import FastAPI, HTTPException, Request
from pydantic import BaseModel

from . import branch_detect
from . import chat_attachments
from . import config
from . import state
from . import claude_runner
from . import agent_client
from . import notify
from . import question_detect
from . import workspaces
from .logging_util import log_event

app = FastAPI()


class RelaySayBody(BaseModel):
    text: str
    sttEngine: str | None = None
    ttsEngine: str | None = None
    phoneTs: str | None = None


class TestSayBody(BaseModel):
    say: str
    raw: str = ""
    kind: str = "done"
    taskId: str = "test"


class RelayTaskBody(BaseModel):
    text: str
    workspace: str = ""
    taskKey: str = ""


class RelayChatBody(BaseModel):
    text: str
    engine: str = "claude"
    workspace: str | None = None
    requestId: str | None = None
    newSession: bool = False
    attachmentIds: list[str] | None = None


_say_retry_task = None
_chat_say_retry_task = None

# How long /relay/say holds the HTTP response open waiting for the real answer
# before falling back to a one-time spoken placeholder and finishing via push instead.
RELAY_SAY_WAIT_SECONDS = 25

STILL_WORKING_ACK = "Still working on it. I'll tell you when it's done."


def _new_pending_entry() -> dict:
    """One of these is created per "task" branch call, and threaded through the
    background pipeline so whichever side (the still-open HTTP request, or the
    pipeline finishing later) gets to the answer first delivers it exactly once."""
    return {
        "future": asyncio.get_event_loop().create_future(),
        "lock": asyncio.Lock(),
        "claimed": False,
    }


async def _deliver_answer(task_id: str, entry: dict | None, say: str, raw: str, kind: str):
    """The single place every exit point of the task pipeline funnels its answer
    through. If /relay/say is still waiting on entry["future"], that request
    delivers the answer as its response. Otherwise (timed out, or there's no entry at
    all, e.g. an exception outside the pipeline), it goes out via push instead -
    exactly one of the two, never both."""
    if entry is None:
        await agent_client.push_say(say=say, raw=raw, kind=kind, task_id=task_id)
        return
    async with entry["lock"]:
        if entry["claimed"]:
            await agent_client.push_say(say=say, raw=raw, kind=kind, task_id=task_id)
            return
        entry["claimed"] = True
        entry["future"].set_result({"say": say, "raw": raw, "kind": kind})


async def _wait_for_answer(task_id: str, entry: dict, request: Request) -> str:
    """Waits up to RELAY_SAY_WAIT_SECONDS for the pipeline to deliver an answer. If it
    doesn't show up in time, claims the response for a fixed placeholder sentence
    instead and lets the pipeline push the real answer once it's ready."""
    try:
        result = await asyncio.wait_for(asyncio.shield(entry["future"]), timeout=RELAY_SAY_WAIT_SECONDS)
        timed_out = False
    except asyncio.TimeoutError:
        async with entry["lock"]:
            if entry["claimed"]:
                # The pipeline finished at (almost) the same moment the wait timed
                # out. Prefer delivering the real answer here over losing it.
                result = entry["future"].result()
                timed_out = False
            else:
                entry["claimed"] = True
                result = None
                timed_out = True

    if await request.is_disconnected():
        log_event("relay_say_client_disconnected", taskId=task_id, timed_out=timed_out)
        if not timed_out:
            # The answer was about to be the HTTP response, but nobody's there to
            # read it anymore, so push it instead.
            await agent_client.push_say(
                say=result["say"], raw=result["raw"], kind=result["kind"], task_id=task_id
            )
        return ""

    if timed_out:
        log_event("relay_say_timed_out_ack", taskId=task_id)
        return STILL_WORKING_ACK
    return result["say"]


def _log_background_task_exception(
    stage: str, task_id: str, task: asyncio.Task, entry: dict | None = None
) -> None:
    """A fire-and-forget task's exception would otherwise only show up as "Task
    exception was never retrieved" on stderr, with nobody watching. This logs it, and
    also notifies (in its own task, since a done callback can't await)."""
    exc = task.exception() if not task.cancelled() else None
    if exc is None:
        return
    log_event(
        "background_task_exception",
        stage=stage,
        taskId=task_id,
        error=repr(exc),
    )
    if task_id:
        # So a progress check on this taskId reports a problem instead of quietly
        # staying "running" forever.
        state.append_task_event(task_id, "error", note=f"{stage} aborted with exception: {exc!r}")

    async def _notify_then_log():
        try:
            await notify.handle_pipeline_failure(task_id, stage, repr(exc))
        except Exception as notify_exc:  # the notify itself failing should still be logged
            log_event(
                "background_task_exception_notify_failed",
                stage=stage,
                taskId=task_id,
                error=repr(notify_exc),
            )
        if task_id:
            # Without this, a crash here means the phone never hears anything back.
            try:
                await _deliver_answer(
                    task_id,
                    entry,
                    say="Something went wrong while working on this.",
                    raw=f"{stage} aborted with exception: {exc!r}",
                    kind="error",
                )
            except Exception as push_exc:
                log_event(
                    "background_task_exception_push_say_failed",
                    stage=stage,
                    taskId=task_id,
                    error=repr(push_exc),
                )

    asyncio.create_task(_notify_then_log())


def _spawn_guarded(coro, stage: str, task_id: str = "", entry: dict | None = None) -> asyncio.Task:
    """asyncio.create_task, fire-and-forget, but with a done callback guaranteeing a
    failure gets logged and notified instead of disappearing silently."""
    task = asyncio.create_task(coro)
    task.add_done_callback(lambda t: _log_background_task_exception(stage, task_id, t, entry))
    return task


@app.on_event("startup")
async def on_startup():
    global _say_retry_task, _chat_say_retry_task
    interrupted = state.mark_running_tasks_interrupted()
    log_event("startup", interrupted_count=len(interrupted), interrupted=interrupted)
    for ev in interrupted:
        await agent_client.push_say(
            say="The task I was running got interrupted when the server restarted. Please say it again.",
            raw="",
            kind="error",
            task_id=ev.get("taskId", ""),
        )
    # The say queue survives a restart in its state file, so the retry loop needs to
    # start running again too.
    _say_retry_task = _spawn_guarded(agent_client.retry_loop(), stage="say_retry_loop")
    _chat_say_retry_task = _spawn_guarded(agent_client.chat_retry_loop(), stage="chat_say_retry_loop")


@app.get("/healthz")
async def healthz():
    return {"ok": True}


@app.post("/relay/test-say")
async def relay_test_say(body: TestSayBody):
    status_code, response_text = await agent_client.push_say(
        say=body.say, raw=body.raw, kind=body.kind, task_id=body.taskId
    )
    return {"pushed": True, "agent_status_code": status_code, "agent_response": response_text}


def _speakable_workspace(workspace: str) -> str:
    """A short, speakable name for the workspace, rather than reading a whole path
    aloud."""
    if not workspace:
        return "that task"
    normalized = workspace.rstrip("/")
    label = config.WORKSPACE_LABELS.get(normalized)
    if label:
        return label
    return os.path.basename(normalized) or "that task"


def _progress_answer() -> str:
    latest = state.latest_task_event()
    if latest is None:
        return "There's no task running yet."
    status = latest.get("status")
    workspace = _speakable_workspace(latest.get("workspace", ""))
    if status == "running":
        return f"Still working on {workspace}."
    if status == "done":
        return f"The {workspace} task is done."
    if status == "question":
        return f"I have a follow-up question about {workspace}: {latest.get('say', '')}"
    if status == "error":
        return f"Something went wrong with {workspace}."
    if status == "interrupted":
        return f"The {workspace} task got interrupted. Please say it again."
    return f"The {workspace} task status is {status}."


def _raw_answer() -> str:
    events = state.read_all_task_events()
    for ev in reversed(events):
        if ev.get("raw"):
            return ev["raw"]
    return "There's nothing to read back yet."


_SPOKEN_LINE_RE = re.compile(r"^\s*SPOKEN:\s*(.+)$", re.IGNORECASE)


def _extract_spoken(raw_text: str) -> str:
    """Pulls the "SPOKEN: ..." line the worker was asked to end with. If there's more
    than one, the last one wins (the final answer). If there's none, falls back to the
    first couple of sentences of the raw text."""
    spoken = None
    for line in (raw_text or "").splitlines():
        m = _SPOKEN_LINE_RE.match(line)
        if m:
            spoken = m.group(1).strip()
    if spoken:
        return spoken
    sentences = question_detect.split_sentences(raw_text)
    return " ".join(sentences[:2]) or "Done, but I have nothing to say about it."


@app.post("/relay/say")
async def relay_say(body: RelaySayBody, request: Request):
    task_id = str(uuid.uuid4())
    phone_ts = body.phoneTs or datetime.datetime.now().isoformat()
    log_event(
        "phone_text_received",
        taskId=task_id,
        text=body.text,
        sttEngine=body.sttEngine,
        ttsEngine=body.ttsEngine,
        phoneTs=phone_ts,
    )

    pending = state.read_pending_question()
    branch, reason = branch_detect.detect(body.text, has_pending_question=bool(pending))
    log_event("branch_detect", taskId=task_id, branch=branch, reason=reason)

    if branch == "progress":
        answer = _progress_answer()
        log_event("relay_say_progress_answer", taskId=task_id, answer=answer)
        return {"ack": answer, "taskId": task_id}

    if branch == "raw":
        answer = _raw_answer()
        log_event("relay_say_raw_answer", taskId=task_id, answer=answer)
        return {"ack": answer, "taskId": task_id, "raw": answer}

    # branch == "task": hold the response open until the pipeline has an answer, or
    # until RELAY_SAY_WAIT_SECONDS runs out and a placeholder sentence is sent
    # instead, with the real answer following later via push.
    state.append_task_event(task_id, "running", text=body.text)
    entry = _new_pending_entry()
    _spawn_guarded(
        _run_task_pipeline(task_id, body.text, entry), stage="run_task_pipeline", task_id=task_id, entry=entry
    )
    answer = await _wait_for_answer(task_id, entry, request)
    return {"ack": answer, "taskId": task_id}


async def _run_task_pipeline(task_id: str, text: str, entry: dict):
    pending = state.read_pending_question()
    decision = await claude_runner.call_intake_claude(text, pending, task_id=task_id)
    log_event("intake_decision", taskId=task_id, decision=decision, pendingQuestion=pending)

    if pending and decision.get("answeredPending"):
        state.clear_pending_question()

    if decision.get("error") == "auth":
        state.append_task_event(task_id, "error", note="intake auth error")
        await notify.handle_auth_error(task_id, decision.get("raw", ""))
        await _deliver_answer(
            task_id,
            entry,
            say="The intake Claude's login looks like it expired.",
            raw=decision.get("raw", ""),
            kind="error",
        )
        return

    if decision.get("error"):
        state.append_task_event(task_id, "error", note=decision.get("error"))
        await _deliver_answer(
            task_id,
            entry,
            say="Something went wrong while figuring out which task this was.",
            raw=str(decision),
            kind="error",
        )
        return

    ask_boss = decision.get("askBoss")
    if ask_boss:
        state.append_task_event(
            task_id, "question", workspace=decision.get("workspace", ""), say=ask_boss
        )
        state.set_pending_question(
            task_id=task_id,
            workspace=decision.get("workspace", ""),
            session_id="",
            say=ask_boss,
            source="intake_askboss",
            original_text=text,
        )
        await _deliver_answer(task_id, entry, say=ask_boss, raw=ask_boss, kind="question")
        return

    workspace = decision.get("workspace")
    prompt = decision.get("prompt", text)
    action = decision.get("action")
    resume_session_id = decision.get("sessionId") if action == "continue" else None

    if resume_session_id:
        known_ids = {s.get("sessionId") for s in state.read_voice_sessions()}
        if resume_session_id not in known_ids:
            log_event(
                "worker_resume_rejected",
                taskId=task_id,
                sessionId=resume_session_id,
                workspace=workspace,
                reason="not_in_voice_sessions_list",
            )
            state.append_task_event(
                task_id,
                "error",
                workspace=workspace,
                note="resume session not in voice-sessions list",
                sessionId=resume_session_id,
            )
            await _deliver_answer(
                task_id,
                entry,
                say="I couldn't find that chat, so I didn't continue it.",
                raw=f"sessionId {resume_session_id} is not in the voice-sessions list",
                kind="error",
            )
            return

    result = await claude_runner.call_worker_claude(
        workspace, prompt, resume_session_id, task_id=task_id
    )

    if result.get("auth_error"):
        state.append_task_event(task_id, "error", workspace=workspace, note="worker auth error")
        await notify.handle_auth_error(task_id, result.get("raw", ""))
        await _deliver_answer(
            task_id,
            entry,
            say="The worker Claude's login looks like it expired.",
            raw=result.get("raw", ""),
            kind="error",
        )
        return

    if result.get("timed_out"):
        await _deliver_answer(
            task_id,
            entry,
            say="This is taking a while. I'll let you know when it's done.",
            raw="",
            kind="progress",
        )
        return

    if not result.get("ok"):
        state.append_task_event(
            task_id, "error", workspace=workspace, note="worker failed", raw=result.get("raw", "")
        )
        await _deliver_answer(
            task_id,
            entry,
            say="Something went wrong while working on this.",
            raw=result.get("raw", ""),
            kind="error",
        )
        return

    # Only mark it resumable once the worker call actually succeeded.
    state.upsert_voice_session(workspace, result["sessionId"], prompt)

    raw_text = result.get("raw", "")
    summary = _extract_spoken(raw_text)

    is_question, question_evidence = question_detect.looks_like_question(summary)
    log_event(
        "question_detect",
        taskId=task_id,
        isQuestion=is_question,
        evidence=question_evidence,
    )
    kind = "question" if is_question else "done"
    status = "question" if is_question else "done"

    state.append_task_event(
        task_id,
        status,
        workspace=workspace,
        sessionId=result["sessionId"],
        raw=raw_text,
        say=summary,
        questionEvidence=question_evidence,
    )
    if is_question:
        state.set_pending_question(
            task_id=task_id,
            workspace=workspace,
            session_id=result["sessionId"],
            say=raw_text,
            source="worker_question",
        )
    await _deliver_answer(task_id, entry, say=summary, raw=raw_text, kind=kind)


@app.get("/workspaces/list")
async def workspaces_list(path: str | None = None):
    """Folder picker for the phone's task buttons and typed-chat: no path lists the
    configured workspace roots (config.json's "workspaces"); a path lists that folder's
    own subfolders. A path outside every configured root gets back no items at all —
    the phone never learns whether it even exists."""
    if not path:
        return {"items": workspaces.list_roots()}
    found = workspaces.list_subfolders(path)
    if found is None:
        found = []
    return {"items": found}


async def _run_workspace_prompt(task_id: str, task_key: str, workspace: str, prompt: str, resume_session_id: str | None = None):
    """Shared by /relay/task and /relay/chat's "claude" engine: runs prompt in
    workspace with the worker Claude call and pushes the result to the agent's
    /api/chat/say, keyed by task_key so the agent can unlock the task button (if any)
    that started it. resume_session_id is always None for a task button (every run is
    its own fresh session); typed chat passes the workspace's last session to continue
    it, or None for its own "start a new conversation" request."""
    state.append_task_event(task_id, "running", workspace=workspace, text=prompt)
    result = await claude_runner.call_worker_claude(workspace, prompt, resume_session_id=resume_session_id, task_id=task_id)

    if result.get("auth_error"):
        state.append_task_event(task_id, "error", workspace=workspace, note="worker auth error")
        await notify.handle_auth_error(task_id, result.get("raw", ""))
        await agent_client.push_chat_say(
            text="The worker Claude's login looks like it expired.",
            kind="error", task_key=task_key, ok=False, workspace=workspace,
        )
        return

    if result.get("timed_out"):
        state.append_task_event(task_id, "error", workspace=workspace, note="worker timed out")
        await agent_client.push_chat_say(
            text="This is taking too long, so I gave up on it.",
            kind="error", task_key=task_key, ok=False, workspace=workspace,
        )
        return

    if not result.get("ok"):
        state.append_task_event(task_id, "error", workspace=workspace, note="worker failed", raw=result.get("raw", ""))
        await agent_client.push_chat_say(
            text="Something went wrong while working on this.",
            kind="error", task_key=task_key, ok=False, workspace=workspace,
        )
        return

    state.upsert_voice_session(workspace, result["sessionId"], prompt)
    raw_text = result.get("raw", "")
    summary = _extract_spoken(raw_text)
    state.append_task_event(task_id, "done", workspace=workspace, sessionId=result["sessionId"], raw=raw_text, say=summary)
    await agent_client.push_chat_say(text=summary, kind="done", task_key=task_key, ok=True, workspace=workspace)


@app.post("/relay/chat/attachment")
async def relay_chat_attachment(request: Request, name: str = ""):
    """The agent (ChatAttachmentsApi.cs) streams a phone-uploaded file's raw bytes
    straight through to here, since its own container has no mounted folder to save
    them in. Saved under CHAT_ATTACH_DIR (never a configured workspace); the response
    carries only the id this relay assigns — a later /relay/chat message refers to the
    file by that id, never by a path the phone itself made up."""
    content_length = request.headers.get("content-length")
    try:
        declared_size = int(content_length) if content_length is not None else None
    except ValueError:
        declared_size = None
    if declared_size is None or declared_size <= 0 or declared_size > config.CHAT_ATTACH_MAX_BYTES:
        raise HTTPException(status_code=413, detail="file is too big")

    dest_dir = chat_attachments.dest_dir_for_today()
    safe_name = chat_attachments.sanitize_filename(name)
    dest_path = chat_attachments.unique_path(dest_dir, safe_name)
    if not chat_attachments.is_within(dest_path, config.CHAT_ATTACH_DIR):
        raise HTTPException(status_code=400, detail="bad save path")

    tmp_path = dest_path + ".part"
    written = 0
    try:
        with open(tmp_path, "wb") as f:
            async for chunk in request.stream():
                written += len(chunk)
                if written > config.CHAT_ATTACH_MAX_BYTES:
                    raise HTTPException(status_code=413, detail="file is too big")
                f.write(chunk)
    except HTTPException:
        try:
            os.remove(tmp_path)
        except OSError:
            pass
        raise
    except Exception as e:
        try:
            os.remove(tmp_path)
        except OSError:
            pass
        log_event("relay_chat_attachment_save_failed", error=str(e))
        raise HTTPException(status_code=500, detail="save failed") from e
    os.rename(tmp_path, dest_path)

    attachment_id = chat_attachments.add(dest_path, os.path.basename(dest_path), written)
    log_event("relay_chat_attachment_saved", id=attachment_id, name=os.path.basename(dest_path), size=written)
    return {"ok": True, "id": attachment_id, "name": os.path.basename(dest_path), "size": written}


@app.post("/relay/task")
async def relay_task(body: RelayTaskBody):
    """A task button's run. Always answers right away with a short acknowledgement —
    unlike /relay/say, this never holds the HTTP response open — and pushes the real
    result to the agent's /api/chat/say once the worker Claude call finishes, which
    unlocks the button (see Program.cs's POST /api/tasks/run and /api/chat/say)."""
    task_id = str(uuid.uuid4())
    log_event("relay_task_received", taskId=task_id, taskKey=body.taskKey, workspace=body.workspace, textLength=len(body.text))

    if not body.workspace or workspaces.allowed_root_for(body.workspace) is None:
        state.append_task_event(task_id, "error", workspace=body.workspace, note="workspace not in the configured workspaces")
        return {"ack": "That folder isn't one of the ones I'm allowed to work in.", "taskId": task_id}

    _spawn_guarded(
        _run_workspace_prompt(task_id, body.taskKey, body.workspace, body.text),
        stage="relay_task", task_id=task_id,
    )
    return {"ack": "Working on it.", "taskId": task_id}


@app.post("/relay/chat")
async def relay_chat(body: RelayChatBody):
    """A typed-chat message (see Program.cs's POST /api/chat). Same immediate-ack,
    later-push shape as /relay/task. Only the "claude" engine is implemented here —
    there is no local language model in this relay (see the README) — "gemma" gets a
    polite error back instead of a 502."""
    task_id = str(uuid.uuid4())
    log_event(
        "relay_chat_received", taskId=task_id, engine=body.engine, workspace=body.workspace,
        requestId=body.requestId, textLength=len(body.text),
    )

    if body.engine != "claude":
        ack = 'This relay does not support the "' + body.engine + '" engine yet. Use Claude.'
        return {"ack": ack, "taskId": task_id}

    workspace = body.workspace or ""
    if not workspace or workspaces.allowed_root_for(workspace) is None:
        state.append_task_event(task_id, "error", workspace=workspace, note="workspace not in the configured workspaces")
        return {"ack": "That folder isn't one of the ones I'm allowed to work in.", "taskId": task_id}

    resume_session_id = None if body.newSession else state.latest_session_id_for_workspace(workspace)
    attachments = chat_attachments.resolve(body.attachmentIds)
    prompt = chat_attachments.attachments_note(attachments) + body.text

    task_key = body.requestId or task_id
    _spawn_guarded(
        _run_workspace_prompt(task_id, task_key, workspace, prompt, resume_session_id=resume_session_id),
        stage="relay_chat", task_id=task_id,
    )
    return {"ack": "Working on it.", "taskId": task_id}
