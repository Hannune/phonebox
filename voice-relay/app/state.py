import datetime
import fcntl
import json
import os
import uuid

from . import config


def _ensure_state_dir():
    os.makedirs(config.STATE_DIR, exist_ok=True)


def append_task_event(task_id: str, status: str, **fields):
    """Append one line to state/tasks.jsonl. status: running|done|question|error|interrupted."""
    _ensure_state_dir()
    entry = {
        "ts": datetime.datetime.now().isoformat(),
        "taskId": task_id,
        "status": status,
        **fields,
    }
    with open(config.TASKS_FILE, "a", encoding="utf-8") as f:
        fcntl.flock(f.fileno(), fcntl.LOCK_EX)
        try:
            f.write(json.dumps(entry, ensure_ascii=False) + "\n")
        finally:
            fcntl.flock(f.fileno(), fcntl.LOCK_UN)


def read_all_task_events():
    if not os.path.exists(config.TASKS_FILE):
        return []
    events = []
    with open(config.TASKS_FILE, "r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line:
                continue
            try:
                events.append(json.loads(line))
            except json.JSONDecodeError:
                continue
    return events


def last_task_event_per_task():
    latest = {}
    for ev in read_all_task_events():
        latest[ev["taskId"]] = ev
    return latest


def latest_task_event():
    events = read_all_task_events()
    return events[-1] if events else None


def mark_running_tasks_interrupted():
    """On startup: close out any task still marked running as interrupted. Returns the list."""
    latest = last_task_event_per_task()
    interrupted = []
    for task_id, ev in latest.items():
        if ev.get("status") == "running":
            append_task_event(
                task_id,
                "interrupted",
                workspace=ev.get("workspace"),
                note="interrupted by server restart",
            )
            interrupted.append(ev)
    return interrupted


def read_voice_sessions():
    _ensure_state_dir()
    if not os.path.exists(config.VOICE_SESSIONS_FILE):
        return []
    with open(config.VOICE_SESSIONS_FILE, "r", encoding="utf-8") as f:
        try:
            return json.load(f)
        except json.JSONDecodeError:
            return []


def write_voice_sessions(sessions):
    _ensure_state_dir()
    tmp_path = config.VOICE_SESSIONS_FILE + ".tmp"
    with open(tmp_path, "w", encoding="utf-8") as f:
        fcntl.flock(f.fileno(), fcntl.LOCK_EX)
        try:
            json.dump(sessions, f, ensure_ascii=False, indent=2)
        finally:
            fcntl.flock(f.fileno(), fcntl.LOCK_UN)
    os.replace(tmp_path, config.VOICE_SESSIONS_FILE)


def set_pending_question(
    task_id: str, workspace: str, session_id: str, say: str, source: str, original_text: str = ""
):
    """Called right after we asked the boss a follow-up question. If more than one piles up,
    only the most recent is kept (overwritten)."""
    _ensure_state_dir()
    entry = {
        "taskId": task_id,
        "workspace": workspace or "",
        "sessionId": session_id or "",
        "say": say,
        "source": source,  # "intake_askboss" | "worker_question"
        "originalText": original_text,
        "ts": datetime.datetime.now().isoformat(),
    }
    tmp_path = config.PENDING_QUESTION_FILE + ".tmp"
    with open(tmp_path, "w", encoding="utf-8") as f:
        fcntl.flock(f.fileno(), fcntl.LOCK_EX)
        try:
            json.dump(entry, f, ensure_ascii=False, indent=2)
        finally:
            fcntl.flock(f.fileno(), fcntl.LOCK_UN)
    os.replace(tmp_path, config.PENDING_QUESTION_FILE)


def read_pending_question():
    """Returns None if there isn't one, or if it's older than the TTL (and clears it then).
    Otherwise returns the dict."""
    _ensure_state_dir()
    if not os.path.exists(config.PENDING_QUESTION_FILE):
        return None
    with open(config.PENDING_QUESTION_FILE, "r", encoding="utf-8") as f:
        try:
            entry = json.load(f)
        except json.JSONDecodeError:
            return None
    ts = entry.get("ts")
    try:
        asked_at = datetime.datetime.fromisoformat(ts)
    except (TypeError, ValueError):
        return None
    age = datetime.datetime.now() - asked_at
    if age > datetime.timedelta(minutes=config.PENDING_QUESTION_TTL_MINUTES):
        clear_pending_question()
        return None
    return entry


def clear_pending_question():
    _ensure_state_dir()
    if os.path.exists(config.PENDING_QUESTION_FILE):
        os.remove(config.PENDING_QUESTION_FILE)


def read_say_queue():
    """Items not yet delivered to the agent, or still retrying, in order. Delivered items
    are not kept here."""
    _ensure_state_dir()
    if not os.path.exists(config.SAY_QUEUE_FILE):
        return []
    with open(config.SAY_QUEUE_FILE, "r", encoding="utf-8") as f:
        try:
            return json.load(f)
        except json.JSONDecodeError:
            return []


def write_say_queue(items):
    _ensure_state_dir()
    tmp_path = config.SAY_QUEUE_FILE + ".tmp"
    with open(tmp_path, "w", encoding="utf-8") as f:
        fcntl.flock(f.fileno(), fcntl.LOCK_EX)
        try:
            json.dump(items, f, ensure_ascii=False, indent=2)
        finally:
            fcntl.flock(f.fileno(), fcntl.LOCK_UN)
    os.replace(tmp_path, config.SAY_QUEUE_FILE)


def enqueue_say(say: str, raw: str, kind: str, task_id: str) -> str:
    """Write a say to the queue file before attempting to deliver it, so retries survive
    a restart. The id guards against delivering the same item twice."""
    say_id = str(uuid.uuid4())
    items = read_say_queue()
    items.append(
        {
            "sayId": say_id,
            "say": say,
            "raw": raw,
            "kind": kind,
            "taskId": task_id,
            "createdAt": datetime.datetime.now().isoformat(),
            "attempts": 0,
        }
    )
    write_say_queue(items)
    return say_id


def read_chat_say_queue():
    """Same shape and reasoning as read_say_queue, but for the task-button/typed-chat
    answer queue (see agent_client.push_chat_say)."""
    _ensure_state_dir()
    if not os.path.exists(config.CHAT_SAY_QUEUE_FILE):
        return []
    with open(config.CHAT_SAY_QUEUE_FILE, "r", encoding="utf-8") as f:
        try:
            return json.load(f)
        except json.JSONDecodeError:
            return []


def write_chat_say_queue(items):
    _ensure_state_dir()
    tmp_path = config.CHAT_SAY_QUEUE_FILE + ".tmp"
    with open(tmp_path, "w", encoding="utf-8") as f:
        fcntl.flock(f.fileno(), fcntl.LOCK_EX)
        try:
            json.dump(items, f, ensure_ascii=False, indent=2)
        finally:
            fcntl.flock(f.fileno(), fcntl.LOCK_UN)
    os.replace(tmp_path, config.CHAT_SAY_QUEUE_FILE)


def enqueue_chat_say(text: str, kind: str, task_key: str, ok: bool, workspace: str) -> str:
    """Write a chat/task-button answer to the queue file before attempting to deliver
    it, so retries survive a restart. The id guards against delivering it twice."""
    say_id = str(uuid.uuid4())
    items = read_chat_say_queue()
    items.append(
        {
            "sayId": say_id,
            "text": text,
            "kind": kind,
            "taskKey": task_key,
            "ok": ok,
            "workspace": workspace,
            "createdAt": datetime.datetime.now().isoformat(),
            "attempts": 0,
        }
    )
    write_chat_say_queue(items)
    return say_id


def upsert_voice_session(workspace: str, session_id: str, prompt: str):
    """Called only after a worker Claude call succeeded (a failed session never becomes
    resumable)."""
    sessions = read_voice_sessions()
    for s in sessions:
        if s.get("sessionId") == session_id:
            s["lastPrompt"] = prompt
            s["updatedAt"] = datetime.datetime.now().isoformat()
            write_voice_sessions(sessions)
            return
    sessions.append(
        {
            "sessionId": session_id,
            "workspace": workspace,
            "lastPrompt": prompt,
            "createdAt": datetime.datetime.now().isoformat(),
            "updatedAt": datetime.datetime.now().isoformat(),
        }
    )
    write_voice_sessions(sessions)


def latest_session_id_for_workspace(workspace: str) -> str | None:
    """The most recently updated resumable session for this workspace (by updatedAt),
    for typed chat to continue the same conversation on its next message — None if
    there isn't one yet, so the caller starts a fresh session instead."""
    candidates = [s for s in read_voice_sessions() if s.get("workspace") == workspace and s.get("sessionId")]
    if not candidates:
        return None
    candidates.sort(key=lambda s: s.get("updatedAt") or "", reverse=True)
    return candidates[0]["sessionId"]
