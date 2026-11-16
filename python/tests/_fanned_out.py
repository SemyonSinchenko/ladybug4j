"""A package database whose small sources fan out to every worker, for the stream release tests.

A root pipeline's result collector publishes batches of up to 16,384 rows per worker, and a
source smaller than one worker's share of rows runs one worker. So the committed fixtures'
2500- and 6000-row results stream in one batch. The release-order and mid-stream cancellation
tests need several batches, so they open their fixture through JPype with four threads and one
row per worker, and every worker publishes its own batches.
"""

from __future__ import annotations

import threading
import weakref
from pathlib import Path

import ladybug4j
from ladybug4j import _bridge, _jvm, database as database_module

THREADS = 4


class FannedOutDatabase:
    """A package :class:`ladybug4j.Database` over a Java database with one row per worker."""

    def __init__(self, path: Path) -> None:
        import jpype

        _jvm.ensure_started()
        execution = (
            jpype.JClass("io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions")
            .withThreads(THREADS)
            .withRowsPerWorker(1)
        )
        options = jpype.JClass("io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions").defaults().withExecution(
            execution
        )
        self.java = jpype.JClass("io.github.semyonsinchenko.ladybug4j.main.Database").open(
            jpype.JClass("java.nio.file.Path").of(str(path)), options
        )
        session = _bridge.Session(
            jpype.JClass("io.github.semyonsinchenko.ladybug4j.main.client.ClientSession").over(self.java)
        )
        # The same state Database.__init__ sets up, over the borrowed Java database.
        database = ladybug4j.Database.__new__(ladybug4j.Database)
        database._path = str(path)
        database._lock = threading.Lock()
        database._connections = weakref.WeakSet()
        database._session = session
        _jvm.register_database(database)
        database._finalizer = weakref.finalize(database, database_module._close_session, session)
        self.database = database

    def close(self) -> None:
        self.database.close()
        self.java.close()
