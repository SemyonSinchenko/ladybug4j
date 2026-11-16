"""A stream failure, and a database change caught by the next query, raise package errors, not pyarrow errors."""

from __future__ import annotations

import os
import shutil
import time

import pyarrow as pa
import pytest

import ladybug4j
from _blocking import BlockedDatabase
from conftest import BULK_DB
from ladybug4j import _jvm
from ladybug4j.query_result import stream_error

PAGE_SIZE = 4096


def rewrite_page(path) -> None:
    """Writes page 1 back unchanged, which moves the file's modification time, as change 38's tests do."""
    with open(path, "r+b") as file:
        file.seek(PAGE_SIZE)
        page = file.read(PAGE_SIZE)
        file.seek(PAGE_SIZE)
        file.write(page)


def test_a_database_change_mid_stream_fails_the_next_query_with_a_database_error(jvm, tmp_path):
    path = tmp_path / "bulk-db"
    shutil.copyfile(BULK_DB, path)
    an_hour_ago = time.time() - 3600 - 0.007
    os.utime(path, (an_hour_ago, an_hour_ago))
    # One worker publishes into a one-batch hand-off, so production cannot finish before the rewrite.
    opened = BlockedDatabase(path, workers=1)
    try:
        connection = ladybug4j.Connection(opened.database)
        result = connection.execute("MATCH (b:bulk) RETURN b.id")
        first = result._state._read_next()
        rewrite_page(path)
        # A query checks the file only when it starts, so the running one ends normally.
        assert first.num_rows + result.get_as_arrow().num_rows == 131_080
        with pytest.raises(ladybug4j.DatabaseError) as raised:
            connection.execute("MATCH (b:bulk) RETURN b.id")
        error = raised.value
        assert error.code == "LBJ-storage-database-changed"
        assert not isinstance(error, (pa.ArrowException, OSError))
        assert error.__cause__ is None
    finally:
        opened.close()


def test_a_stream_failure_without_a_code_names_the_log_directory(jvm):
    error = stream_error("IOError: something broke")
    assert error.code == "LBJ-python-arrow-import"
    assert "something broke" in error.message
    assert f"(logs: {_jvm.log_directory()})" in error.message


def test_a_stream_failure_with_a_code_keeps_it():
    error = stream_error("IOError: LBJ-storage-database-changed: the file changed")
    assert isinstance(error, ladybug4j.DatabaseError)
    assert error.message == "the file changed"
