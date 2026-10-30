"""Waiting for Java on the main thread without losing Ctrl-C.

Python delivers signals only to the main thread and only between bytecodes, so a main
thread blocked inside a Java call never sees SIGINT. On the main thread, :func:`call` runs
the Java call on a worker thread and waits in short slices; a ``KeyboardInterrupt`` then
cancels the query and waits for the worker within a bound.

The workers are daemon threads that stay attached to the JVM, at most :data:`WORKERS` of
them, so a worker stuck in Java never delays interpreter exit. Only the main thread uses
them; other threads call Java directly.
"""

from __future__ import annotations

import queue
import threading
from collections.abc import Callable

from .errors import QueryCancelledError

WORKERS = 8
CANCEL_WAIT_SECONDS = 30.0
POLL_SECONDS = 0.1

_work: queue.SimpleQueue[_Task] = queue.SimpleQueue()
_workers: list[threading.Thread] = []
_workers_lock = threading.Lock()
_idle = 0


class _Task:
    __slots__ = ("function", "done", "result", "error")

    def __init__(self, function: Callable[[], object]) -> None:
        self.function = function
        self.done = threading.Event()
        self.result = None
        self.error: BaseException | None = None


def _worker() -> None:
    global _idle
    while True:
        task = _work.get()
        with _workers_lock:
            _idle -= 1
        try:
            task.result = task.function()
        except BaseException as error:  # Delivered to the waiting caller unchanged.
            task.error = error
        finally:
            task.done.set()
            del task
            with _workers_lock:
                _idle += 1


def _submit(task: _Task) -> None:
    global _idle
    with _workers_lock:
        if _idle == 0 and len(_workers) < WORKERS:
            worker = threading.Thread(target=_worker, name=f"ladybug4j-java-{len(_workers)}", daemon=True)
            _workers.append(worker)
            _idle += 1
            worker.start()
    _work.put(task)


def call(function: Callable[[], object], cancel: Callable[[], None]):
    """``function()``, interruptible by Ctrl-C on the main thread.

    On ``KeyboardInterrupt``, calls ``cancel()``, waits up to :data:`CANCEL_WAIT_SECONDS`
    for ``function`` to end, and re-raises the interrupt; if it does not end in time, raises
    ``LBJ-python-cancel-timeout`` instead. The caller releases its result in both cases.
    """
    if threading.current_thread() is not threading.main_thread():
        return function()
    task = _Task(function)
    _submit(task)
    try:
        while not task.done.wait(POLL_SECONDS):
            pass
    except KeyboardInterrupt:
        try:
            cancel()
        except Exception:  # The query may have ended or closed meanwhile; the wait decides.
            pass
        if not task.done.wait(CANCEL_WAIT_SECONDS):
            raise QueryCancelledError(
                "LBJ-python-cancel-timeout",
                f"the query did not stop within {CANCEL_WAIT_SECONDS:g} s of the cancellation "
                f"after Ctrl-C; it releases its state when it ends",
            ) from None
        raise
    if task.error is not None:
        error = task.error
        task.error = None
        raise error
    return task.result
