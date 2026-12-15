import datetime
import fcntl
import json
import os

from . import config


def _today_path():
    date_str = datetime.datetime.now().strftime("%y%m%d")
    os.makedirs(config.LOG_DIR, exist_ok=True)
    return os.path.join(config.LOG_DIR, f"{date_str}.jsonl")


def log_event(event: str, **fields):
    entry = {"ts": datetime.datetime.now().isoformat(), "event": event, **fields}
    path = _today_path()
    with open(path, "a", encoding="utf-8") as f:
        fcntl.flock(f.fileno(), fcntl.LOCK_EX)
        try:
            f.write(json.dumps(entry, ensure_ascii=True) + "\n")
        finally:
            fcntl.flock(f.fileno(), fcntl.LOCK_UN)
