import httpx

from . import config
from .logging_util import log_event


async def _post_webhook(payload: dict):
    if not config.RELAY_WEBHOOK_URL:
        return {"sent": False, "reason": "no RELAY_WEBHOOK_URL configured"}
    try:
        async with httpx.AsyncClient(timeout=10) as client:
            resp = await client.post(config.RELAY_WEBHOOK_URL, json=payload)
            return {"sent": True, "status_code": resp.status_code}
    except Exception as e:
        return {"sent": False, "reason": repr(e)}


async def handle_auth_error(task_id: str, raw_text: str):
    """A Claude call looked like an expired login/auth. Posts a generic JSON payload
    to RELAY_WEBHOOK_URL if one is configured; otherwise just logs it."""
    payload = {
        "event": "auth_error",
        "taskId": task_id,
        "message": "a Claude call failed in a way that looks like an expired login or API key",
        "rawExcerpt": raw_text[:2000],
    }
    result = await _post_webhook(payload)
    # payload is the outgoing webhook body, with its own "event"/"taskId" keys meant for the receiver —
    # splatting it straight into log_event (whose own first argument is also named "event") collided with
    # both of those, so only the fields log_event doesn't already have a name for go through **.
    log_event("auth_error_detected", taskId=task_id, webhookResult=result,
              message=payload["message"], rawExcerpt=payload["rawExcerpt"])
    return result


async def handle_pipeline_failure(task_id: str, stage: str, note: str, raw_text: str = ""):
    """A non-auth pipeline failure (missing cwd, uncaught exception, etc). Same webhook,
    different event name."""
    payload = {
        "event": "pipeline_failure",
        "taskId": task_id,
        "stage": stage,
        "message": note,
        "rawExcerpt": raw_text[:2000],
    }
    result = await _post_webhook(payload)
    log_event("pipeline_failure_detected", taskId=task_id, webhookResult=result,
              stage=stage, message=payload["message"], rawExcerpt=payload["rawExcerpt"])
    return result
