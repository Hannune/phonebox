import os

from . import config

# Never offered to the phone, even inside an allowed workspace.
_DENY_NAMES = {".git", "node_modules", "__pycache__", "secrets"}


def _is_denied(name: str) -> bool:
    return name.startswith(".") or name in _DENY_NAMES


def _roots() -> list[dict]:
    return [
        {"path": w["path"].rstrip("/"), "label": w.get("label") or os.path.basename(w["path"].rstrip("/"))}
        for w in config.WORKSPACES
        if w.get("path")
    ]


def list_roots() -> list[dict]:
    """The configured workspaces (config.json's "workspaces"), as {"path", "name"}."""
    return [{"path": r["path"], "name": r["label"]} for r in _roots()]


def allowed_root_for(path: str) -> str | None:
    """The configured root path is inside (path itself or a descendant of), or None if
    path is outside every configured root."""
    normalized = os.path.normpath(path)
    for root in _roots():
        root_path = root["path"]
        if normalized == root_path or normalized.startswith(root_path + os.sep):
            return root_path
    return None


def list_subfolders(path: str) -> list[dict] | None:
    """Subfolders of path, as {"path", "name"}, sorted by name. None if path is outside
    every configured workspace (the phone never finds out what's really there). Does
    not look inside .git, node_modules, __pycache__, a dotfolder, or anything literally
    named "secrets"; an unreadable or missing folder is just an empty list, not None."""
    if allowed_root_for(path) is None:
        return None
    normalized = os.path.normpath(path)
    if not os.path.isdir(normalized):
        return []
    try:
        names = sorted(os.listdir(normalized))
    except OSError:
        return []
    items = []
    for name in names:
        if _is_denied(name):
            continue
        full = os.path.join(normalized, name)
        if os.path.isdir(full):
            items.append({"path": full, "name": name})
    return items
