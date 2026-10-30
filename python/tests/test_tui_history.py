"""History: bounded, persisted as JSON Lines, de-duplicated against the latest entry."""

from __future__ import annotations

import logging
import os

import pytest

from ladybug4j.tui import history as history_module
from ladybug4j.tui.history import FILE_NAME, History, default_state_directory


def test_append_and_browse(tmp_path):
    history = History(tmp_path)
    history.append("RETURN 1")
    history.append("RETURN 2")
    assert history.previous() == "RETURN 2"
    assert history.previous() == "RETURN 1"
    assert history.previous() is None
    assert history.next() == "RETURN 2"
    assert history.next() == ""
    assert history.next() is None


def test_the_draft_comes_back_past_the_latest_entry(tmp_path):
    history = History(tmp_path)
    history.append("RETURN 1")
    history.append("RETURN 2")
    assert history.previous("MATCH (n)") == "RETURN 2"
    # Only the first step back keeps the buffer it replaces.
    assert history.previous("RETURN 2") == "RETURN 1"
    assert history.next() == "RETURN 2"
    assert history.next() == "MATCH (n)"
    assert history.next() is None
    history.append("RETURN 3")
    assert history.previous("") == "RETURN 3" and history.next() == ""


def test_an_equal_latest_entry_is_not_repeated(tmp_path):
    history = History(tmp_path)
    for statement in ["RETURN 1", "RETURN 1", "RETURN 2", "RETURN 1"]:
        history.append(statement)
    assert history.entries == ["RETURN 1", "RETURN 2", "RETURN 1"]
    assert len((tmp_path / FILE_NAME).read_text().splitlines()) == 3


def test_multi_line_entries_survive_a_restart(tmp_path):
    statement = "MATCH (p:Person)\nWHERE p.name = 'ü'\nRETURN p"
    History(tmp_path).append(statement)
    History(tmp_path).append("RETURN 1")
    reloaded = History(tmp_path)
    assert reloaded.entries == [statement, "RETURN 1"]
    assert reloaded.previous() == "RETURN 1" and reloaded.previous() == statement


def test_the_history_keeps_the_latest_thousand_and_rewrites_above_two_thousand_lines(tmp_path):
    history = History(tmp_path)
    for index in range(2_000):
        history.append(f"RETURN {index}")
    path = tmp_path / FILE_NAME
    assert len(path.read_text().splitlines()) == 2_000
    assert history.entries == [f"RETURN {index}" for index in range(1_000, 2_000)]
    assert History(tmp_path).entries == history.entries
    history.append("RETURN 2000")
    assert len(path.read_text().splitlines()) == 1_000
    assert History(tmp_path).entries == [f"RETURN {index}" for index in range(1_001, 2_001)]


@pytest.mark.skipif(os.geteuid() == 0, reason="root writes into read-only directories")
def test_an_unwritable_directory_is_logged_and_ignored(tmp_path, caplog):
    state = tmp_path / "state"
    state.mkdir()
    state.chmod(0o500)
    try:
        with caplog.at_level(logging.WARNING, logger="ladybug4j"):
            history = History(state)
            history.append("RETURN 1")
        assert history.entries == ["RETURN 1"]
        assert "cannot be written" in caplog.text
    finally:
        state.chmod(0o700)


def test_a_failing_write_is_logged_and_ignored(tmp_path, caplog):
    # The state directory path is a file, so creating it fails also for root.
    blocker = tmp_path / "state"
    blocker.write_text("")
    with caplog.at_level(logging.WARNING, logger="ladybug4j"):
        history = History(blocker / "nested")
        history.append("RETURN 1")
    assert history.entries == ["RETURN 1"]
    assert "cannot be written" in caplog.text


def test_the_default_directory_follows_xdg_state_home(monkeypatch, tmp_path):
    monkeypatch.setenv("XDG_STATE_HOME", str(tmp_path))
    assert default_state_directory() == tmp_path / "ladybug4j"
    monkeypatch.delenv("XDG_STATE_HOME")
    monkeypatch.setenv("HOME", str(tmp_path))
    assert default_state_directory() == tmp_path / ".local" / "state" / "ladybug4j"
    assert history_module.KEPT_ENTRIES == 1_000
