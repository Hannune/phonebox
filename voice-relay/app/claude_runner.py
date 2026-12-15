import asyncio
import json
import os
import uuid

from . import config
from . import notify
from . import state
from .logging_util import log_event
from .prompts.intake_prompt import (
    INTAKE_PROMPT_TEMPLATE,
    build_intake_rules,
    build_pending_question_context,
    build_voice_sessions_prompt,
)

_session_locks: dict[str, asyncio.Lock] = {}
_locks_guard = asyncio.Lock()

SPOKEN_INSTRUCTION = (
    "\n\nWhen you are done, end your reply with one line starting exactly with "
    '"SPOKEN: " followed by one or two short sentences, in plain spoken English, '
    "summarizing the result for a listener who cannot see any text — no file paths, "
    "code, or markdown in that line. If you need to ask the boss something before you "
    "can finish, make that question the content of the SPOKEN line instead, and end "
    "the sentence with a question mark."
)


async def _get_session_lock(session_id: str) -> asyncio.Lock:
    async with _locks_guard:
        lock = _session_locks.get(session_id)
        if lock is None:
            lock = asyncio.Lock()
            _session_locks[session_id] = lock
        return lock


def looks_like_auth_error(text: str) -> bool:
    lowered = (text or "").lower()
    return any(kw.lower() in lowered for kw in config.AUTH_KEYWORDS)


def _check_prompt_for_prod_leak(prompt: str) -> bool:
    """Before calling the real Claude CLI, check whether the production state
    directory path leaked into the prompt text. Returns True (call forbidden) if so,
    and logs it either way."""
    found = config.PROD_STATE_DIR in (prompt or "")
    log_event(
        "prompt_prod_path_check",
        found=found,
        prodStateDir=config.PROD_STATE_DIR,
        promptLen=len(prompt or ""),
    )
    return found


async def call_intake_claude(
    text: str, pending_question: dict | None = None, task_id: str = ""
) -> dict:
    """Intake Claude: always a new chat. Returns a decision dict, or {"error": ...}."""
    session_id = str(uuid.uuid4())
    intake_prompt = (
        build_intake_rules(config.WORKSPACES)
        + "\n\n"
        + INTAKE_PROMPT_TEMPLATE.format(text=text)
        + build_voice_sessions_prompt(state.read_voice_sessions())
        + build_pending_question_context(pending_question)
    )
    if _check_prompt_for_prod_leak(intake_prompt):
        return {
            "error": "prompt_prod_leak",
            "raw": "intake prompt contained the production state path; call blocked",
        }
    if not os.path.isdir(config.INTAKE_WORKSPACE):
        note = f"INTAKE_WORKSPACE does not exist: {config.INTAKE_WORKSPACE}"
        log_event("intake_workspace_missing", taskId=task_id, workspace=config.INTAKE_WORKSPACE)
        await notify.handle_pipeline_failure(task_id, "intake_workspace_check", note)
        return {"error": "intake_workspace_missing", "raw": note}
    args = [
        "-p",
        "--output-format",
        "json",
        "--permission-mode",
        "dontAsk",
        "--allowedTools",
        "",
        "--session-id",
        session_id,
    ]
    log_event(
        "intake_call_start",
        sessionId=session_id,
        textLen=len(text),
        pendingQuestion=pending_question,
    )
    result = await _run_claude_in_dir(
        config.INTAKE_WORKSPACE, args, intake_prompt, config.WORKER_TIMEOUT_SECONDS
    )
    log_event(
        "intake_call_end",
        sessionId=session_id,
        returncode=result["returncode"],
        timed_out=result["timed_out"],
        stdout=result["stdout"],
        stderr=result["stderr"],
        spawn_error=result.get("spawn_error"),
    )
    if result.get("spawn_error"):
        note = f"could not start intake Claude: {result['spawn_error']}"
        await notify.handle_pipeline_failure(task_id, "intake_spawn", note)
        return {"error": "intake_spawn_failed", "raw": result["spawn_error"]}
    if result["timed_out"] or result["returncode"] != 0:
        if looks_like_auth_error(result["stdout"] + result["stderr"]):
            return {"error": "auth", "raw": result["stdout"] + result["stderr"]}
        return {"error": "intake_failed", "raw": result["stdout"] + result["stderr"]}

    try:
        wrapper = json.loads(result["stdout"])
        inner_text = wrapper.get("result", "")
        decision = json.loads(inner_text)
    except (json.JSONDecodeError, AttributeError, KeyError) as e:
        return {"error": f"intake_parse_failed: {e!r}", "raw": result["stdout"]}
    decision["_intakeSessionId"] = session_id
    return decision


async def _run_claude_in_dir(cwd: str, args: list[str], prompt: str, timeout: int):
    try:
        proc = await asyncio.create_subprocess_exec(
            config.CLAUDE_BIN,
            *args,
            cwd=cwd,
            stdin=asyncio.subprocess.PIPE,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
        )
    except OSError as e:
        # cwd missing (FileNotFoundError) or the claude binary not found (ENOENT), etc.
        log_event("claude_spawn_failed", cwd=cwd, args=args, error=repr(e))
        return {
            "timed_out": False,
            "returncode": None,
            "stdout": "",
            "stderr": "",
            "spawn_error": repr(e),
        }
    try:
        stdout, stderr = await asyncio.wait_for(
            proc.communicate(prompt.encode("utf-8")), timeout=timeout
        )
    except asyncio.TimeoutError:
        proc.kill()
        await proc.wait()
        return {"timed_out": True, "returncode": None, "stdout": "", "stderr": ""}
    return {
        "timed_out": False,
        "returncode": proc.returncode,
        "stdout": stdout.decode("utf-8", errors="replace"),
        "stderr": stderr.decode("utf-8", errors="replace"),
    }


async def call_worker_claude(
    workspace: str, prompt: str, resume_session_id: str | None, task_id: str = ""
):
    """The worker Claude. Resumes with -r if resume_session_id is set, otherwise starts
    a fresh session-id."""
    new_session_id = resume_session_id or str(uuid.uuid4())
    full_prompt = prompt + SPOKEN_INSTRUCTION
    if _check_prompt_for_prod_leak(full_prompt):
        return {
            "ok": False,
            "sessionId": new_session_id,
            "timed_out": False,
            "raw": "worker prompt contained the production state path; call blocked",
            "auth_error": False,
        }
    base_args = [
        "-p",
        "--output-format",
        "json",
        "--permission-mode",
        "dontAsk",
        "--allowedTools",
        "Read,Glob,Grep,Bash,Edit,Write",
    ]
    if resume_session_id:
        args = base_args + ["-r", resume_session_id]
    else:
        args = base_args + ["--session-id", new_session_id]

    lock = await _get_session_lock(new_session_id)
    async with lock:
        log_event(
            "worker_call_start",
            sessionId=new_session_id,
            workspace=workspace,
            resumed=bool(resume_session_id),
        )
        result = await _run_claude_in_dir(
            workspace, args, full_prompt, config.WORKER_TIMEOUT_SECONDS
        )
        log_event(
            "worker_call_end",
            sessionId=new_session_id,
            workspace=workspace,
            returncode=result["returncode"],
            timed_out=result["timed_out"],
            stdout=result["stdout"],
            stderr=result["stderr"],
            spawn_error=result.get("spawn_error"),
        )

    if result.get("spawn_error"):
        note = f"could not start worker Claude (workspace={workspace}): {result['spawn_error']}"
        await notify.handle_pipeline_failure(task_id, "worker_spawn", note)
        return {
            "ok": False,
            "sessionId": new_session_id,
            "timed_out": False,
            "raw": result["spawn_error"],
            "auth_error": False,
        }

    combined = result["stdout"] + result["stderr"]
    if result["timed_out"]:
        return {
            "ok": False,
            "sessionId": new_session_id,
            "timed_out": True,
            "raw": "",
            "auth_error": False,
        }
    if result["returncode"] != 0:
        return {
            "ok": False,
            "sessionId": new_session_id,
            "timed_out": False,
            "raw": combined,
            "auth_error": looks_like_auth_error(combined),
        }
    try:
        wrapper = json.loads(result["stdout"])
        raw_text = wrapper.get("result", "")
    except json.JSONDecodeError:
        raw_text = result["stdout"]
    return {
        "ok": True,
        "sessionId": new_session_id,
        "timed_out": False,
        "raw": raw_text,
        "auth_error": looks_like_auth_error(raw_text),
    }
