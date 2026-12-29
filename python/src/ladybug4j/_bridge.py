"""The only module that imports JPype; it calls nothing in Java but ``ClientSession``.

``jpype`` is imported inside functions, so importing the package and running the pre-start
checks has no JPype side effects. Every Java failure is translated here: a client exception
becomes the package error of its code, and any other Java throwable becomes
``LBJ-python-java-error`` with its stack trace in ``python.log``. The translated error is
raised outside the ``except`` block, so no Java exception is attached as cause or context.
"""

from __future__ import annotations

import atexit
import functools
import logging
import os
import sys
from pathlib import Path

from .errors import JvmError, Ladybug4jError, error_for

logger = logging.getLogger("ladybug4j")


class Session:
    """An open Java ``ClientSession``; opaque to every module but this one."""

    __slots__ = ("_java", "__weakref__")

    def __init__(self, java: object) -> None:
        self._java = java


def jvm_started() -> bool:
    import jpype

    return bool(jpype.isJVMStarted())


def start(libjvm: Path, jar: Path, options: list[str], log_directory: Path, level: str) -> str:
    """Starts the JVM with ``options`` and initializes embedded logging; returns the version.

    During the start, file descriptors 1 and 2 of the process point to ``jvm-startup.log``,
    so the JVM's own output, such as its incubator-module warning, never reaches the
    terminal. Other threads that write to the terminal in that window lose their output
    into the log too.
    """
    import jpype
    import jpype.config

    # The JVM outlives the interpreter: pyarrow may release exported arrays during finalization,
    # and their release callbacks are upcalls into the JVM, which a destroyed JVM cannot run.
    jpype.config.destroy_jvm = False
    startup_log = log_directory / "jvm-startup.log"
    failure = None
    with open(startup_log, "ab") as log:
        sys.stdout.flush()
        sys.stderr.flush()
        saved_out = os.dup(1)
        saved_err = os.dup(2)
        try:
            os.dup2(log.fileno(), 1)
            os.dup2(log.fileno(), 2)
            jpype.startJVM(
                *options,
                jvmpath=str(libjvm),
                classpath=[str(jar)],
                convertStrings=False,
                interrupt=False,
            )
        except Exception as error:  # JPype raises OSError, RuntimeError, or SystemError here.
            failure = JvmError(
                "LBJ-python-jvm-start-failed",
                f"the JVM did not start ({type(error).__name__}: {error}); its own output is "
                f"in {startup_log}",
            )
        finally:
            os.dup2(saved_out, 1)
            os.dup2(saved_err, 2)
            os.close(saved_out)
            os.close(saved_err)
    if failure is not None:
        raise failure
    # Registered after JPype's exit hook, so it runs first.
    atexit.register(_stop_reference_queue)
    version = call(lambda: _client_session().initializeEmbedded(str(log_directory), level))
    return str(version)


def _stop_reference_queue() -> None:
    """Stops JPype's reference queue before the interpreter finalizes.

    The JVM stays alive through finalization, and the queue's thread would otherwise take the
    GIL to drop Python objects after the interpreter can no longer give it, which aborts the
    process. Python objects that Java still holds then stay alive until the process ends.
    """
    try:
        import jpype

        jpype.JClass("org.jpype.ref.JPypeReferenceQueue").getInstance().stop()
    except Exception:  # A JVM that is already shut down has no queue to stop.
        pass


def shutdown() -> None:
    """Destroys the JVM; the caller has checked that no exported array is alive."""
    import jpype
    import jpype.config

    jpype.config.destroy_jvm = True
    jpype.shutdownJVM()


def call(java_call):
    """Runs ``java_call`` and translates any Java failure into a package error."""
    import jpype

    translated = None
    try:
        return java_call()
    except jpype.JException as error:
        translated = _translate(error)
        del error
    raise translated


def _translate(error) -> Ladybug4jError:
    if isinstance(error, _client_exception()):
        start, end = int(error.spanStart()), int(error.spanEnd())
        message = error.getMessage()
        return error_for(
            str(error.code()),
            "" if message is None else str(message),
            None if start < 0 else (start, end),
        )
    java_type = str(error.getClass().getName())
    try:
        trace = error.stacktrace()
    except Exception:  # A broken JVM may fail to render the trace too.
        trace = f"{java_type}: (no stack trace available)"
    logger.error("unexpected Java failure %s\n%s", java_type, trace)
    from . import _jvm

    return Ladybug4jError(
        "LBJ-python-java-error",
        f"unexpected Java failure {java_type}; its stack trace is in python.log "
        f"{_jvm.log_hint()}",
    )


@functools.cache
def _client_session():
    import jpype

    return jpype.JClass("io.github.semyonsinchenko.ladybug4j.main.client.ClientSession")


@functools.cache
def _client_exception():
    import jpype

    return jpype.JClass("io.github.semyonsinchenko.ladybug4j.api.ClientException")


def default_codegen_mode() -> str:
    """The Java name of the engine's default codegen mode, such as ``INTERPRETED``."""
    return str(call(lambda: _client_session().defaultCodegenMode()))


def opt_in_optimizer_rules() -> tuple[str, ...]:
    """The names of the built-in optimizer rules the jar offers."""
    return tuple(str(name) for name in call(lambda: _client_session().optInOptimizerRules()))


def default_optimizer_rules() -> tuple[str, ...]:
    """The names of the built-in optimizer rules that are on unless switched off."""
    return tuple(str(name) for name in call(lambda: _client_session().defaultOptimizerRules()))


def open_session(
    path: str,
    memory_budget: int,
    threads: int,
    codegen: str,
    optimizer_rules: list[str],
    disabled_optimizer_rules: list[str] | None = None,
    spill_dir: str = "",
    max_spill: int = 0,
    share_process_budget: bool = True,
) -> Session:
    """Opens ``path`` with the data budget in bytes, a worker count (0 for the engine
    default), a Java codegen mode name such as ``ADAPTIVE``, the built-in optimizer rule names to
    switch on and to switch off, the spill directory (empty for spilling off), and the spill quota in bytes (0
    for none). With ``share_process_budget`` the database also draws from the one budget all
    such databases of the process share, sized by the first of them."""
    import jpype

    rules = jpype.JArray(jpype.JString)(optimizer_rules)
    disabled = jpype.JArray(jpype.JString)(disabled_optimizer_rules or [])
    return Session(
        call(
            lambda: _client_session().open(
                path,
                memory_budget,
                threads,
                codegen,
                rules,
                disabled,
                spill_dir,
                jpype.JLong(max_spill),
                share_process_budget,
            )
        )
    )


def validate_time_zone(session: Session, zone: str) -> None:
    call(lambda: session._java.validateTimeZone(zone))


def prepare(
    session: Session,
    query: str,
    parameters: list[tuple[str, str, object]] | None = None,
    time_zone: str = "UTC",
) -> int:
    """Prepares ``query`` with ``parameters``, ``(kind, name, value)`` triples of the kinds
    ``null``, ``bool``, ``int64``, ``date`` (days since 1970-01-01), ``interval`` (months, days,
    microseconds) and ``string``.

    The values travel in a Java parameter set, which the Java prepare consumes whether it
    succeeds or fails; the set is closed here if anything fails before that.
    """
    if not parameters:
        return int(call(lambda: session._java.prepare(query, 0, time_zone)))
    handle = int(call(lambda: session._java.createParameters()))
    try:
        for kind, name, value in parameters:
            _set_parameter(session, handle, kind, name, value)
    except BaseException:
        try:
            call(lambda: session._java.closeParameters(handle))
        except Exception:  # noqa: BLE001 - the original failure is the one to report
            pass
        raise
    return int(call(lambda: session._java.prepare(query, handle, time_zone)))


def _set_parameter(session: Session, handle: int, kind: str, name: str, value: object) -> None:
    import jpype

    java = session._java
    if kind == "null":
        call(lambda: java.setNullParameter(handle, name))
    elif kind == "bool":
        call(lambda: java.setBoolParameter(handle, name, value))
    elif kind == "int64":
        call(lambda: java.setInt64Parameter(handle, name, value))
    elif kind == "int128":
        low, high = _words(value)
        call(lambda: java.setInt128Parameter(handle, name, low, high))
    elif kind == "decimal":
        unscaled, precision, scale = value
        low, high = _words(unscaled)
        call(lambda: java.setDecimalParameter(handle, name, low, high, precision, scale))
    elif kind == "double":
        call(lambda: java.setDoubleParameter(handle, name, value))
    elif kind == "date":
        call(lambda: java.setDateParameter(handle, name, value))
    elif kind == "timestamp":
        type_name, count = value
        call(lambda: java.setTimestampParameter(handle, name, type_name, count))
    elif kind == "interval":
        months, days, micros = value
        call(lambda: java.setIntervalParameter(handle, name, months, days, micros))
    elif kind == "string":
        call(lambda: java.setStringParameter(handle, name, value))
    elif kind == "uuid":
        # The canonical 128-bit value as two signed 64-bit words.
        low, high = _words(value - (1 << 128) if value >= 1 << 127 else value)
        call(lambda: java.setUuidParameter(handle, name, low, high))
    elif kind == "blob":
        call(lambda: java.setBlobParameter(handle, name, value))
    elif kind == "list":
        kinds, sizes, longs, doubles, text, ends = value
        call(
            lambda: java.setListParameter(
                handle,
                name,
                jpype.JArray(jpype.JByte)(kinds),
                jpype.JArray(jpype.JInt)(sizes),
                jpype.JArray(jpype.JLong)(longs),
                jpype.JArray(jpype.JDouble)(doubles),
                jpype.JArray(jpype.JByte)(text),
                jpype.JArray(jpype.JInt)(ends),
            )
        )
    else:
        raise ValueError(f"unknown parameter kind {kind!r}")


def _words(value: int) -> tuple[int, int]:
    """The signed 64-bit low and high words of a 128-bit two's complement integer."""
    low = value & 0xFFFF_FFFF_FFFF_FFFF
    if low >= 1 << 63:
        low -= 1 << 64
    return low, value >> 64


def open_parameter_sets(session: Session) -> int:
    """The number of parameter sets the session holds; for tests."""
    return int(call(lambda: session._java.openParameterSetCount()))


def run(session: Session, handle: int, profile: bool = False) -> None:
    """Runs a prepared handle; with ``profile`` the execution also times every operator."""
    call(lambda: session._java.run(handle, profile))


def cancel(session: Session, handle: int) -> None:
    call(lambda: session._java.cancel(handle))


def close_result(session: Session, handle: int) -> None:
    call(lambda: session._java.closeResult(handle))


def export_stream(session: Session, handle: int, stream_address: int) -> None:
    call(lambda: session._java.exportStream(handle, stream_address))


def memory_status(session: Session, stream_address: int) -> None:
    call(lambda: session._java.memoryStatus(stream_address))


def catalog(session: Session, stream_address: int) -> None:
    call(lambda: session._java.catalog(stream_address))


def completions(session: Session, text: str, cursor: int, stream_address: int) -> None:
    call(lambda: session._java.completions(text, cursor, stream_address))


def explain(
    session: Session, query: str, mode: int, stream_address: int, time_zone: str = "UTC"
) -> None:
    """Mode ``0`` is the physical plan, ``1`` the code generation report."""
    call(lambda: session._java.explain(query, mode, stream_address, time_zone))


def profile(session: Session, handle: int, stream_address: int) -> None:
    call(lambda: session._java.profile(handle, stream_address))


def close(session: Session) -> None:
    call(lambda: session._java.close())


def live_export_count() -> int:
    return int(call(lambda: _client_session().liveExportCount()))
