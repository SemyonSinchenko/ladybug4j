"""Queries that block in Java on purpose, for the GIL and Ctrl-C tests.

The committed fixtures answer every supported query in well under a second, so a test that
needs a query to wait opens the Java database itself, through JPype, with a small memory
budget and fills that budget: the query's first reservation then waits in Java until the
budget is released or the memory-wait timeout ends. A cancel does not wake that wait, so
the timeout bounds how long a cancelled query takes to stop.
"""

from __future__ import annotations

import threading
import weakref
from pathlib import Path

import ladybug4j
from ladybug4j import _bridge, _jvm, database as database_module

BUDGET_BYTES = 64 << 20


class BlockedDatabase:
    """A package :class:`ladybug4j.Database` over a Java database whose budget and workers the test controls."""

    def __init__(self, path: Path, memory_wait_seconds: int = 30, workers: int | None = None) -> None:
        import jpype

        java_database_class = jpype.JClass("io.github.semyonsinchenko.ladybug4j.main.Database")
        duration = jpype.JClass("java.time.Duration")
        defaults = jpype.JClass("io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions").defaults()
        # The hog takes the whole budget. With the rules whose statistics passes run at the first
        # prepare, the blocked query then finds the page cache without frames and fails on its
        # first page instead of waiting for the budget (draft 536): this database plans without them.
        rules = defaults.optimizerRules().withOptOut("DegreeMomentEstimates").withOptOut("ClosureSampleEstimates")
        options = (
            defaults.withMemoryBudgetBytes(BUDGET_BYTES)
            .withMemoryWaitTimeout(duration.ofSeconds(memory_wait_seconds))
            .withOptimizerRules(rules)
        )
        if workers is not None:
            options = options.withExecution(
                jpype.JClass("io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions")(
                    workers, duration.ofMinutes(2), duration.ofSeconds(30)
                )
            )
        self.java = java_database_class.open(jpype.JClass("java.nio.file.Path").of(str(path)), options)
        self.memory = self.java.memory()
        self.hog = self.memory.createHolder(
            "test-hog", jpype.JClass("io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool").EXECUTION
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

    def fill(self) -> None:
        self.memory.reserve(self.hog, self.memory.budgetBytes() - self.memory.totalBytes())

    def release(self) -> None:
        self.memory.release(self.hog, self.hog.bytes())

    def release_after(self, seconds: float) -> threading.Timer:
        timer = threading.Timer(seconds, self.release)
        timer.start()
        return timer

    def close(self) -> None:
        self.release()
        self.hog.close()
        self.database.close()
        self.java.close()
