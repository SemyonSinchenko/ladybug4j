"""A stream that fails after its first batch raises a package error, not a pyarrow error."""

from __future__ import annotations

import os
import shutil
import time

import pyarrow as pa
import pytest

import ladybug4j
from _blocking import BlockedDatabase
from conftest import BULK_DB

PAGE_SIZE = 4096


def rewrite_page(path) -> None:
    """Writes page 1 back unchanged, which moves the file's modification time, as change 38's tests do."""
    with open(path, "r+b") as file:
        file.seek(PAGE_SIZE)
        page = file.read(PAGE_SIZE)
        file.seek(PAGE_SIZE)
        file.write(page)


def test_a_database_change_mid_stream_is_a_database_error(jvm, tmp_path):
    path = tmp_path / "bulk-db"
    shutil.copyfile(BULK_DB, path)
    an_hour_ago = time.time() - 3600 - 0.007
    os.utime(path, (an_hour_ago, an_hour_ago))
    # One worker publishes into a one-batch hand-off, so production cannot finish before the rewrite.
    opened = BlockedDatabase(path, workers=1)
    try:
        result = ladybug4j.Connection(opened.database).execute("MATCH (b:bulk) RETURN b.id")
        first = result._state._read_next()
        first_values = first.column(0).to_pylist()
        rewrite_page(path)
        with pytest.raises(ladybug4j.DatabaseError) as raised:
            result.get_as_arrow()
        error = raised.value
        assert error.code == "LBJ-storage-database-changed"
        assert not isinstance(error, (pa.ArrowException, OSError))
        assert error.__cause__ is None
        assert first.column(0).to_pylist() == first_values
    finally:
        opened.close()
