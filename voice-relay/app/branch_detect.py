import re

from . import config

# progress: a short utterance that only asks about progress. If it also carries a new
# request (a verb asking for new work), it's not progress.
_DEFAULT_PROGRESS_PATTERNS = [
    r"how'?s it going",
    r"how far (did you get|are you)",
    r"what'?s the progress",
    r"are you done",
    r"is it done",
    r"did you finish",
    r"still working on it",
    r"any update",
]

# Looks like a new request when it appears alongside a progress phrase (so the whole
# utterance goes to "task" instead of "progress").
_DEFAULT_NEW_REQUEST_PATTERNS = [
    r"\bmake\b",
    r"\bbuild\b",
    r"\bcreate\b",
    r"\bfix\b",
    r"\breport\b",
    r"\band then\b",
    r"\balso\b",
]

_PROGRESS_MAX_LEN = 40

# raw: the word "original"/"raw" plus a read/show verb, or a short fixed phrase that's
# clear without that word ("read that back to me").
_DEFAULT_RAW_WITH_WORD_PATTERNS = [
    r"\b(original|raw)\b.{0,20}\b(read|show|say)\b",
    r"\b(read|show|say)\b.{0,20}\b(original|raw)\b",
]
_DEFAULT_RAW_WITHOUT_WORD_PATTERNS = [
    r"^read that back( to me)?[.!]?$",
    r"^say that again[.!]?$",
    r"^repeat that[.!]?$",
]

_RAW_MAX_LEN = 40

# The only exception while a pending question is open: the whole utterance matches one
# of these fixed phrases exactly.
_RAW_EXACT_PHRASES_WHILE_PENDING = {
    "read the original",
    "show me the original",
    "read that back",
    "say that again",
}


def _compile_patterns(key: str, default: list[str]) -> re.Pattern:
    patterns = config.BRANCH_PATTERNS.get(key, default)
    return re.compile("|".join(patterns), re.IGNORECASE)


_PROGRESS_RE = _compile_patterns("progressPatterns", _DEFAULT_PROGRESS_PATTERNS)
_NEW_REQUEST_RE = _compile_patterns("newRequestPatterns", _DEFAULT_NEW_REQUEST_PATTERNS)
_RAW_WITH_WORD_RE = _compile_patterns("rawWithWordPatterns", _DEFAULT_RAW_WITH_WORD_PATTERNS)
_RAW_WITHOUT_WORD_RE = _compile_patterns(
    "rawWithoutWordPatterns", _DEFAULT_RAW_WITHOUT_WORD_PATTERNS
)


def detect(text: str, has_pending_question: bool) -> tuple[str, str]:
    """Returns (branch, reason). branch is progress|raw|task.

    If a question is pending, always "task" (never let a plain follow-up be mistaken
    for a progress check) — unless the whole utterance exactly matches one of the raw
    phrases, which stays "raw"."""
    stripped = (text or "").strip()
    lowered = stripped.lower()

    if has_pending_question:
        exact = lowered.rstrip(".!?")
        if exact in _RAW_EXACT_PHRASES_WHILE_PENDING:
            return "raw", "raw_exact_phrase_despite_pending"
        return "task", "pending_question_present"

    if _RAW_WITH_WORD_RE.search(lowered):
        return "raw", "raw_word_plus_read_verb"

    if len(stripped) <= _RAW_MAX_LEN and _RAW_WITHOUT_WORD_RE.search(lowered):
        return "raw", "raw_short_no_word_but_clear"

    if len(stripped) <= _PROGRESS_MAX_LEN:
        if _PROGRESS_RE.search(lowered) and not _NEW_REQUEST_RE.search(lowered):
            return "progress", "progress_short_match"
    else:
        if _PROGRESS_RE.search(lowered) and _NEW_REQUEST_RE.search(lowered):
            return "task", "progress_pattern_but_new_request_attached"

    return "task", "no_rule_matched_default_task"
