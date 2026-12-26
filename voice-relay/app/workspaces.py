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


def _real(path: str) -> str:
    """realpath, not just normpath: resolves symlinks so a link inside an allowed
    workspace can't point outside it and still pass the "is this allowed" check."""
    return os.path.realpath(path).rstrip("/") or "/"


def _has_denied_component(path: str, root_path: str) -> bool:
    """True if any path component between root_path and path (inclusive of path's own
    last component) is a dotfolder or one of _DENY_NAMES — so a request for the hidden
    or secrets folder itself is refused the same as it's hidden from a directory
    listing, not just excluded from the listing's own contents."""
    rest = path[len(root_path):].strip("/")
    return any(_is_denied(part) for part in rest.split("/") if part)


def allowed_root_for(path: str) -> str | None:
    """The configured root path (as configured, not resolved) if path's real location is
    that root itself or a real descendant of it, and no component of path from the root
    down is a dotfolder or named "secrets" — None otherwise (outside every configured
    root, reached only through a symlink that escapes it, or itself a denied name)."""
    if not path:
        return None
    real_path = _real(path)
    for root in _roots():
        root_path = root["path"]
        real_root = _real(root_path)
        if real_root == "/":
            if _has_denied_component(real_path, ""):
                return None
            return root_path
        if real_path == real_root or real_path.startswith(real_root + os.sep):
            if _has_denied_component(real_path, real_root):
                return None
            return root_path
    return None


def list_subfolders(path: str) -> list[dict] | None:
    """Subfolders of path, as {"path", "name"}, sorted by name. None if path is outside
    every configured workspace (the phone never finds out what's really there). Does
    not look inside .git, node_modules, __pycache__, a dotfolder, or anything literally
    named "secrets"; an unreadable or missing folder is just an empty list, not None."""
    if allowed_root_for(path) is None:
        return None
    real_path = _real(path)
    if not os.path.isdir(real_path):
        return []
    try:
        names = sorted(os.listdir(real_path))
    except OSError:
        return []
    items = []
    for name in names:
        if _is_denied(name):
            continue
        full = os.path.join(real_path, name)
        if os.path.isdir(full):
            items.append({"path": full, "name": name})
    return items
