"""The statement at the editor cursor, located from Pygments tokens."""

from __future__ import annotations

import pytest

from ladybug4j.tui.statements import statement_at, statement_span


def at(marked: str) -> str | None:
    """``statement_at`` of ``marked`` with ``|`` marking the cursor."""
    offset = marked.index("|")
    return statement_at(marked.replace("|", "", 1), offset)


@pytest.mark.parametrize(
    ("marked", "expected"),
    [
        ("RETURN 1;\nRETURN |2;", "RETURN 2"),
        ("RETURN 1;\n|RETURN 2;", "RETURN 2"),
        ("RET|URN 1;\nRETURN 2;", "RETURN 1"),
        ("MATCH (p:Person)\n|WHERE p.ID > 1\nRETURN p.ID;\nRETURN 2;", "MATCH (p:Person)\nWHERE p.ID > 1\nRETURN p.ID"),
        ("RETURN 1;|\nRETURN 2;", "RETURN 1"),
        ("RETURN 1; |RETURN 2;", "RETURN 2"),
        ("RETURN 1;  |", "RETURN 1"),
        ("RETURN 1;\nRETURN 2;\n\n|", "RETURN 2"),
        ("RETURN 1|", "RETURN 1"),
    ],
)
def test_the_statement_at_the_cursor(marked, expected):
    assert at(marked) == expected


@pytest.mark.parametrize(
    ("marked", "expected"),
    [
        ("RETURN 'a;|b' AS s;", "RETURN 'a;b' AS s"),
        ('RETURN "a;b" AS s; RETURN |2;', "RETURN 2"),
        ("RETURN 1 // a;| b\n;", "RETURN 1 // a; b"),
        ("RETURN /* a;b */ |1;", "RETURN /* a;b */ 1"),
        ("MATCH (p) RETURN p.`odd;|name`;", "MATCH (p) RETURN p.`odd;name`"),
    ],
)
def test_a_semicolon_in_a_string_or_comment_does_not_separate(marked, expected):
    assert at(marked) == expected


@pytest.mark.parametrize(
    "marked",
    ["|", "   |  ", "RETURN 1;\n  |  ;RETURN 2;", "// only a comment|", "RETURN 1;\n/* c */ |;", "RETURN 1;\n// c|"],
)
def test_whitespace_and_comment_only_statements_are_nothing_to_run(marked):
    assert at(marked) is None


def test_non_ascii_text_keeps_code_point_offsets():
    assert at("RETURN 'ü;ß' AS s;\nRETURN '日本|' AS t;") == "RETURN '日本' AS t"
    assert at("RETURN 'ü;ß' A|S s;\nRETURN '日本' AS t;") == "RETURN 'ü;ß' AS s"


def span(marked: str) -> str | None:
    """The raw text of ``statement_span`` of ``marked`` with ``|`` marking the cursor."""
    offset = marked.index("|")
    text = marked.replace("|", "", 1)
    found = statement_span(text, offset)
    return None if found is None else text[found[0] : found[1]]


@pytest.mark.parametrize(
    ("marked", "expected"),
    [
        ("RETURN 1;\nMATCH (n) RET|", "\nMATCH (n) RET"),
        ("RETURN 1;|", ""),
        ("RET|URN 1;\nRETURN 2;", "RETURN 1"),
        ("MATCH (n)\nWHERE n.x = 1\nRET|", "MATCH (n)\nWHERE n.x = 1\nRET"),
        ("RETURN 'a;b' AS s; RETURN /* ; */ x|", " RETURN /* ; */ x"),
        ("RETURN 1 // a; b\n|", "RETURN 1 // a; b\n"),
        ("RETURN 'ü;日' AS s;\nRETURN n.fir|", "\nRETURN n.fir"),
    ],
)
def test_the_raw_span_of_the_statement_being_typed(marked, expected):
    assert span(marked) == expected


def test_an_offset_outside_the_text_has_no_span():
    assert statement_span("RETURN 1", 9) is None
    assert statement_span("RETURN 1", -1) is None
    assert statement_span("", 0) == (0, 0)
