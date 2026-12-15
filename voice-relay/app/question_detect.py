import re

from . import config

# Phrases that read as a follow-up question even without a "?", once trailing
# punctuation is stripped.
_DEFAULT_QUESTION_SUFFIXES = [
    "should i",
    "do you want me to",
    "which one",
    "which one would you like",
    "is that okay",
    "let me know which",
    "want me to",
]

_SENTENCE_SPLIT_RE = re.compile(r"(?<=[.!?])\s+|\n+")


def _question_suffixes() -> list[str]:
    return config.QUESTION_SUFFIXES_OVERRIDE or _DEFAULT_QUESTION_SUFFIXES


def split_sentences(text: str) -> list[str]:
    """Splits by newline as well as by sentence-ending punctuation."""
    text = (text or "").strip()
    if not text:
        return []
    parts = _SENTENCE_SPLIT_RE.split(text)
    return [p.strip() for p in parts if p.strip()]


def looks_like_question(text: str) -> tuple[bool, str]:
    """Returns (True, matching sentence) if any sentence/line in text reads as a
    follow-up question, else (False, "")."""
    for sentence in split_sentences(text):
        if sentence.endswith("?"):
            return True, sentence
        stripped = sentence.rstrip(".! \t").lower()
        for suffix in _question_suffixes():
            if suffix in stripped and (
                stripped.endswith(suffix) or stripped.startswith(suffix)
            ):
                return True, sentence
    return False, ""
