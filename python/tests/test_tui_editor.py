"""CypherEditor: Pygments highlighting through the TextArea highlight hook, and what to run."""

from __future__ import annotations

import asyncio

from textual.app import App, ComposeResult

from ladybug4j.tui.editor import CypherEditor

SAMPLE = "MATCH (p:Person) WHERE p.name = 'x' RETURN p.age + 1 // note\nRETURN 'ünï' AS s, 22"


class EditorApp(App):
    def __init__(self, text: str) -> None:
        super().__init__()
        self.text = text

    def compose(self) -> ComposeResult:
        yield CypherEditor(self.text)


def code_point_highlights(editor: CypherEditor) -> dict[int, set[tuple[str, str]]]:
    """Per row, ``(highlight name, highlighted text)`` with byte columns turned into code points."""
    found: dict[int, set[tuple[str, str]]] = {}
    for row, line in enumerate(editor.document.lines):
        encoded = line.encode("utf-8")
        for start, end, name in editor._highlights.get(row, []):
            text = encoded[start:end].decode("utf-8") if end is not None else encoded[start:].decode("utf-8")
            found.setdefault(row, set()).add((name, text))
    return found


def run_pilot(text: str, check) -> None:
    async def scenario():
        app = EditorApp(text)
        async with app.run_test() as pilot:
            await pilot.pause()
            check(app.query_one(CypherEditor))

    asyncio.run(scenario())


def test_keywords_strings_numbers_and_comments_are_highlighted():
    def check(editor):
        found = code_point_highlights(editor)
        assert {("keyword", "MATCH"), ("keyword", "WHERE"), ("keyword", "RETURN")} <= found[0]
        assert {("string", "'x'"), ("number", "1"), ("comment", "// note"), ("operator", "+")} <= found[0]
        assert {("keyword", "RETURN"), ("string", "'ünï'"), ("keyword", "AS"), ("number", "22")} <= found[1]
        # The byte columns after the non-ASCII literal point at the code points that follow it.
        line = editor.document.lines[1]
        [(start, end)] = [(s, e) for s, e, name in editor._highlights[1] if name == "number"]
        assert len(line.encode("utf-8")[:start].decode("utf-8")) == line.index("22")

    run_pilot(SAMPLE, check)


def test_highlighting_follows_edits_and_multi_line_comments():
    def check(editor):
        editor.insert("/* a\nb */ ", (0, 0))
        found = code_point_highlights(editor)
        assert ("comment", "/* a") in found[0] and ("comment", "b */") in found[1]
        assert ("keyword", "MATCH") in found[1]

    run_pilot("MATCH (n) RETURN n", check)


def test_the_statement_to_run_is_the_selection_or_the_statement_at_the_cursor():
    def check(editor):
        editor.move_cursor((1, 3))
        assert editor.statement_to_run() == "RETURN 2"
        editor.selection = type(editor.selection)((0, 0), (0, 6))
        assert editor.statement_to_run() == "RETURN"

    run_pilot("RETURN 1;\nRETURN 2;", check)
