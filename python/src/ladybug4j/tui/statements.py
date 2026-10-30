"""Statements of the editor buffer, located from Pygments Cypher tokens.

This is editor presentation, not parsing: a ``;`` token outside string and comment tokens ends
a statement, and the engine still parses exactly the text it is sent. Offsets are code-point
offsets into the buffer text.
"""

from __future__ import annotations

import functools

from pygments.lexer import inherit
from pygments.lexers.graph import CypherLexer
from pygments.token import Comment, Number, Operator, Punctuation


class LadybugCypherLexer(CypherLexer):
    """Pygments' Cypher lexer plus ``/* */`` comments, decimal numbers, and arithmetic
    operators, which it otherwise reports as error tokens."""

    tokens = {
        "root": [
            (r"/\*[\s\S]*?\*/", Comment.Multiline),
            (r"\d+\.\d+(?:e[+-]?\d+)?", Number.Float),
            inherit,
            (r"[+\-/%^]", Operator),
        ],
    }


@functools.cache
def lexer() -> LadybugCypherLexer:
    # stripnl and ensurenl would shift offsets against the buffer text.
    return LadybugCypherLexer(stripnl=False, ensurenl=False)


def tokens(text: str) -> list[tuple[int, object, str]]:
    """``(offset, token type, value)`` of every token of ``text``."""
    return list(lexer().get_tokens_unprocessed(text))


def _segments(text: str) -> list[tuple[int, int, bool]]:
    """``(start, end, has_code)`` of every statement; ``end`` is the offset of its ``;`` or the
    text's end, and ``has_code`` tells whether it holds more than whitespace and comments."""
    segments = []
    start, has_code = 0, False
    for offset, token_type, value in tokens(text):
        if token_type in Punctuation and value == ";":
            segments.append((start, offset, has_code))
            start, has_code = offset + 1, False
        elif not (token_type in Comment or value.isspace()):
            has_code = True
    segments.append((start, len(text), has_code))
    return segments


def statement_span(text: str, offset: int) -> tuple[int, int] | None:
    """The raw ``(start, end)`` of the statement containing ``offset``: from after the previous
    ``;`` to the next one or the text's end; ``None`` for an offset outside the text.

    Unlike :func:`statement_at`, a cursor right after a ``;`` belongs to the next statement,
    which is the one being typed.
    """
    if not 0 <= offset <= len(text):
        return None
    for start, end, _ in _segments(text):
        if start <= offset <= end:
            return start, end
    return None


def statement_at(text: str, offset: int) -> str | None:
    """The statement containing ``offset``, without its ``;`` and surrounding whitespace, or
    ``None`` when it holds only whitespace and comments.

    A cursor on whitespace after a ``;`` on the same line, or on the whitespace after the last
    ``;``, belongs to the statement before it.
    """
    segments = _segments(text)
    index = next(i for i, (start, end, _) in enumerate(segments) if start <= offset <= end)
    start, end, has_code = segments[index]
    if index > 0:
        before_cursor = text[start:offset]
        on_whitespace = offset == len(text) or text[offset].isspace()
        if on_whitespace and before_cursor.strip() == "" and "\n" not in before_cursor:
            index -= 1
        elif index == len(segments) - 1 and text[start:end].strip() == "":
            index -= 1
    start, end, has_code = segments[index]
    if not has_code:
        return None
    return text[start:end].strip()
