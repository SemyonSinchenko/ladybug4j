"""The ``ladybug4j`` console command: ``ladybug4j DB_PATH [options] [-c QUERY | -f FILE | --tui]``,
and ``ladybug4j-tui DB_PATH [options]``, which is ``ladybug4j DB_PATH --tui [options]``.

Every option is one row of :data:`OPTIONS`, which names the engine or JVM setting it maps to;
``--help`` is generated from that table and shows only the text written for people. Every option value is checked before the JVM
starts. The command is a thin layer over the public API: it starts the JVM, opens one
database, and either runs one query and writes its rows, reads queries in a minimal REPL, or
runs the terminal interface of :mod:`ladybug4j.tui`, imported only for ``--tui``.

Exit statuses: 0 success, 1 a package error while reading the query, opening the database,
or running it, 2 a usage or option error, 130 interrupted, 141 standard output closed early.
"""

from __future__ import annotations

import argparse
import importlib.util
import logging
import os
import re
import sys
from collections.abc import Callable, Sequence
from dataclasses import dataclass
from pathlib import Path
from typing import TextIO

from . import _jvm, _memory, _output
from .connection import Connection
from .database import CODEGEN_MODES, Database
from .errors import Ladybug4jError

EXIT_OK = 0
EXIT_ERROR = 1
EXIT_USAGE = 2
EXIT_INTERRUPTED = 130
EXIT_BROKEN_PIPE = 141

PROMPT = "ladybug4j> "
CONTINUATION_PROMPT = "      ...> "
QUIT = ":quit"

logger = logging.getLogger("ladybug4j")


def _invalid(message: str) -> Ladybug4jError:
    return Ladybug4jError("LBJ-python-invalid-argument", message)


def _size(flag: str) -> Callable[[str], int]:
    return lambda text: _memory.parse_size(text, flag)


def _threads(text: str) -> int:
    if not re.fullmatch(r"[0-9]+", text) or int(text) < 1:
        raise _invalid(f"--threads {text!r} is not a positive integer worker count")
    return int(text)


def _max_rows(text: str) -> int:
    if not re.fullmatch(r"[0-9]+", text) or int(text) < 1:
        raise _invalid(f"--max-rows {text!r} is not a positive integer row count")
    return int(text)


def _one_of(flag: str, choices: Sequence[str]) -> Callable[[str], str]:
    def parse(text: str) -> str:
        if text not in choices:
            raise _invalid(f"{flag} {text!r} is not one of {', '.join(choices)}")
        return text

    return parse


def _work_directory(text: str) -> Path:
    """An existing writable directory, or a missing one whose nearest existing ancestor is a
    writable directory; nothing is created."""
    path = Path(text).absolute()
    if path.exists():
        if not path.is_dir():
            raise _invalid(f"--work-dir {path} exists and is not a directory")
        if not os.access(path, os.W_OK | os.X_OK):
            raise _invalid(f"--work-dir {path} is not a writable directory")
        return path
    ancestor = path.parent
    while not ancestor.exists():
        ancestor = ancestor.parent
    if not ancestor.is_dir() or not os.access(ancestor, os.W_OK | os.X_OK):
        raise _invalid(
            f"--work-dir {path} does not exist and cannot be created: its nearest existing "
            f"ancestor {ancestor} is not a writable directory"
        )
    return path


def _jvm_arguments(values: list[str]) -> tuple[str, ...]:
    for value in values:
        _jvm.check_jvm_option(value)
    return tuple(values)


@dataclass(frozen=True)
class CliOption:
    """One option: its flag, its help text for people, its default for people (``None`` when
    there is nothing useful to say), the engine or JVM setting it maps to, and its parser."""

    flag: str
    metavar: str
    help: str
    default: str | None
    target: str
    parse: Callable
    repeatable: bool = False

    @property
    def dest(self) -> str:
        return self.flag.removeprefix("--").replace("-", "_")

    @property
    def help_text(self) -> str:
        return self.help if self.default is None else f"{self.help} (default: {self.default})"


OPTIONS: tuple[CliOption, ...] = (
    CliOption(
        "--max-memory",
        "SIZE",
        "memory limit for the whole process, such as 4GiB",
        "80% of available memory",
        "JVM -Xmx (a quarter, 256 MiB to 8 GiB), 128 MiB JVM overhead, and the rest as the "
        "database memory budget and -XX:MaxDirectMemorySize",
        _size("--max-memory"),
    ),
    CliOption(
        "--threads", "N", "number of worker threads", "one per CPU", "database worker count", _threads
    ),
    CliOption(
        "--codegen",
        "MODE",
        f"query execution mode: {', '.join(CODEGEN_MODES)}",
        "adaptive",
        "database codegen mode (adaptive compiles a part in the background once it has run long"
        " enough and uses the faster of the compiled and the interpreted form while the query runs)",
        _one_of("--codegen", CODEGEN_MODES),
    ),
    CliOption(
        "--work-dir",
        "DIR",
        "directory for temporary files when a query needs more memory than allowed; without it"
        " such a query fails",
        None,
        "DatabaseOptions.work directory (WorkDirectory: spill/; stage profiles stay off)",
        _work_directory,
    ),
    CliOption(
        "--max-spill",
        "SIZE",
        "most disk space those temporary files may use; needs --work-dir",
        None,
        "DatabaseOptions.work spill quota (WorkDirectory)",
        _size("--max-spill"),
    ),
    CliOption(
        "--log-dir",
        "DIR",
        "directory for log files",
        _jvm.DEFAULT_LOG_DIRECTORY,
        "start configuration log directory",
        Path,
    ),
    CliOption(
        "--log-level",
        "LEVEL",
        f"log detail: {', '.join(_jvm.LEVELS)}",
        "INFO",
        "start configuration log level",
        _one_of("--log-level", _jvm.LEVELS),
    ),
    CliOption(
        "--jvm-arg",
        "ARG",
        "extra Java option; can be repeated",
        None,
        "one extra JVM option, after the package's own",
        _jvm_arguments,
        repeatable=True,
    ),
    CliOption(
        "--output",
        "FORMAT",
        f"result format: {', '.join(_output.FORMATS)}",
        "table",
        "how rows reach standard output",
        _one_of("--output", _output.FORMATS),
    ),
    CliOption(
        "--max-rows",
        "N",
        "most rows the terminal interface shows of each result",
        "10000",
        "TUI result row cap (QueryResult.close after N rows cancels the rest)",
        _max_rows,
    ),
)

DEFAULT_MAX_ROWS = 10_000
# Options the terminal interface has no use for; ladybug4j-tui does not offer them.
NOT_FOR_TUI = ("--output",)

EXAMPLES = """examples:
  ladybug4j my.lbdb -c 'MATCH (p:Person) RETURN p.name LIMIT 5'
  ladybug4j my.lbdb -f query.cypher --output csv > result.csv
  ladybug4j my.lbdb                      interactive: end each query with ';', leave with :quit
  ladybug4j my.lbdb --tui                terminal interface with a query editor and a results grid
"""

TUI_EXAMPLES = """examples:
  ladybug4j-tui my.lbdb
  ladybug4j-tui my.lbdb --max-rows 500 --threads 4
"""


@dataclass(frozen=True)
class CliConfig:
    """A validated command line: the start configuration and the database options."""

    database: str
    start: _jvm.StartConfiguration
    threads: int | None
    codegen: str | None
    output: str
    work_dir: Path | None
    max_spill: int | None
    query: str | None
    file: str | None
    tui: bool
    max_rows: int


def _options(tui_command: bool) -> tuple[CliOption, ...]:
    return tuple(option for option in OPTIONS if not (tui_command and option.flag in NOT_FOR_TUI))


def build_parser(tui_command: bool = False) -> argparse.ArgumentParser:
    """The parser of ``ladybug4j``, or of ``ladybug4j-tui``, which has no ``-c``, ``-f``,
    ``--tui``, or ``--output``."""
    parser = argparse.ArgumentParser(
        prog="ladybug4j-tui" if tui_command else "ladybug4j",
        description=(
            "Explore a Ladybug database (read-only) in a terminal interface."
            if tui_command
            else "Query a Ladybug database (read-only)."
        ),
        epilog=TUI_EXAMPLES if tui_command else EXAMPLES,
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    parser.add_argument("database", metavar="DB_PATH", help="database file")
    if not tui_command:
        modes = parser.add_mutually_exclusive_group()
        modes.add_argument("-c", dest="query", metavar="QUERY", help="run QUERY and exit")
        modes.add_argument(
            "-f", dest="file", metavar="FILE", help="run the query in FILE and exit (- reads standard input)"
        )
        modes.add_argument(
            "--tui", action="store_true", help="open a terminal interface with a query editor and a results grid"
        )
    for option in _options(tui_command):
        parser.add_argument(
            option.flag,
            dest=option.dest,
            metavar=option.metavar,
            # argparse applies %-formatting to help texts.
            help=option.help_text.replace("%", "%%"),
            action="append" if option.repeatable else "store",
            default=[] if option.repeatable else None,
        )
    return parser


def _join_option_values(argv: Sequence[str]) -> list[str]:
    """Writes ``--flag VALUE`` as ``--flag=VALUE``, so a value such as ``-XX:+UseZGC`` or
    ``-1G`` reaches its parser instead of being taken for an option."""
    flags = {option.flag for option in OPTIONS}
    joined: list[str] = []
    index = 0
    while index < len(argv):
        token = argv[index]
        if token == "--":
            joined.extend(argv[index:])
            break
        if token in flags and index + 1 < len(argv):
            joined.append(f"{token}={argv[index + 1]}")
            index += 2
        elif token in ("-c", "-f") and index + 1 < len(argv):
            joined.extend(argv[index : index + 2])
            index += 2
        else:
            joined.append(token)
            index += 1
    return joined


def parse_args(argv: Sequence[str], stdout: TextIO, tui_command: bool = False) -> CliConfig:
    """The validated configuration of ``argv`` for ``ladybug4j``, or for ``ladybug4j-tui`` with
    ``tui_command``. Usage errors exit through argparse with status 2; invalid values raise
    ``LBJ-python-invalid-argument``. Starts no JVM."""
    namespace = build_parser(tui_command).parse_args(_join_option_values(argv))
    values = {}
    for option in OPTIONS:
        raw = getattr(namespace, option.dest, None)
        values[option.dest] = option.parse(raw) if option.repeatable or raw is not None else None
    query, file = getattr(namespace, "query", None), getattr(namespace, "file", None)
    tui = tui_command or namespace.tui
    if tui and values["output"] is not None:
        raise _invalid("--output does not apply to --tui; the terminal interface shows rows in its own grid")
    if not tui and values["max_rows"] is not None:
        raise _invalid("--max-rows applies only to --tui")
    if values["max_spill"] is not None and values["work_dir"] is None:
        raise _invalid("--max-spill needs --work-dir: it limits the temporary files written there")
    start = _jvm.StartConfiguration.of(
        values["log_dir"], values["log_level"] or "INFO", values["jvm_arg"], values["max_memory"]
    )
    output = values["output"] or "table"
    if output == "arrow":
        if query is None and file is None:
            raise _invalid("--output arrow needs -c or -f; the REPL writes text formats only")
        if stdout.isatty():
            raise _invalid(
                "--output arrow writes a binary Arrow IPC stream; redirect standard output to a "
                "file or a pipe"
            )
    return CliConfig(
        database=namespace.database,
        start=start,
        threads=values["threads"],
        codegen=values["codegen"],
        output=output,
        work_dir=values["work_dir"],
        max_spill=values["max_spill"],
        query=query,
        file=file,
        tui=tui,
        max_rows=values["max_rows"] or DEFAULT_MAX_ROWS,
    )


def _report(error: Ladybug4jError) -> None:
    """Prints ``code: message`` as one line; a multi-line message, such as a parser error's
    caret display, has its lines joined."""
    message = " ".join(line.strip() for line in error.message.splitlines() if line.strip())
    print(f"{error.code}: {message}", file=sys.stderr, flush=True)


def _read_query(config: CliConfig) -> str | None:
    """The query of ``-c`` or ``-f``, or ``None`` for the REPL; the whole file is one query."""
    if config.file is None:
        return config.query
    try:
        if config.file == "-":
            return sys.stdin.buffer.read().decode("utf-8")
        return Path(config.file).read_bytes().decode("utf-8")
    except (OSError, UnicodeDecodeError) as failure:
        raise _invalid(f"-f {config.file} cannot be read as UTF-8 text: {failure}") from None


def _write(connection: Connection, query: str, output: str) -> None:
    """Prints the result batch by batch as it arrives; closing the result early cancels the query."""
    out = sys.stdout.buffer
    with connection.execute(query) as result:
        writer = _output.open_writer(output, result.get_schema(), out)
        while (batch := result.read_next_batch()) is not None:
            writer.write_batch(batch)
            out.flush()
        writer.close()
    out.flush()


def _repl(connection: Connection, output: str) -> int:
    """Reads queries ending with ``;`` until end of input or ``:quit``; errors do not end it."""
    interactive = sys.stdin.isatty()
    lines: list[str] = []
    while True:
        try:
            if interactive:
                line = input(CONTINUATION_PROMPT if lines else PROMPT)
            else:
                line = sys.stdin.readline()
                if line == "":
                    return EXIT_OK
                line = line.rstrip("\r\n")
        except EOFError:
            return EXIT_OK
        except KeyboardInterrupt:
            lines.clear()
            print(file=sys.stderr)
            continue
        if not lines and line.strip() == QUIT:
            return EXIT_OK
        if not lines and not line.strip():
            continue
        lines.append(line)
        if not line.rstrip().endswith(";"):
            continue
        query = "\n".join(lines)
        lines.clear()
        try:
            _write(connection, query, output)
        except Ladybug4jError as error:
            _report(error)
        except KeyboardInterrupt:
            print("cancelled", file=sys.stderr, flush=True)


def _silence_stdout() -> None:
    """Points standard output at /dev/null, so the interpreter's exit flush cannot fail again."""
    devnull = os.open(os.devnull, os.O_WRONLY)
    os.dup2(devnull, sys.stdout.fileno())
    os.close(devnull)


def _require_textual() -> None:
    if importlib.util.find_spec("textual") is None:
        raise Ladybug4jError(
            "LBJ-python-optional-dependency",
            "the terminal interface needs Textual, which is not installed; install it with the "
            "extra: pip install 'ladybug4j[tui]'",
        )


def main(argv: Sequence[str] | None = None, tui_command: bool = False) -> int:
    """Runs the command on ``argv`` (default: ``sys.argv[1:]``) and returns its exit status;
    ``tui_command`` runs it as ``ladybug4j-tui``."""
    try:
        config = parse_args(sys.argv[1:] if argv is None else argv, sys.stdout, tui_command)
        if config.tui:
            _require_textual()
    except SystemExit as exit_request:  # argparse: --help, or a usage error.
        return exit_request.code if isinstance(exit_request.code, int) else EXIT_USAGE
    except Ladybug4jError as error:
        _report(error)
        return EXIT_USAGE
    try:
        query = _read_query(config)
        _jvm.start(config.start)
        with Database(
            config.database,
            threads=config.threads,
            codegen=config.codegen,
            work_dir=config.work_dir,
            max_spill=config.max_spill,
        ) as database:
            if config.tui:
                from . import tui

                tui.run(database, config.max_rows)
                return EXIT_OK
            with Connection(database) as connection:
                if query is None:
                    return _repl(connection, config.output)
                _write(connection, query, config.output)
        return EXIT_OK
    except Ladybug4jError as error:
        _report(error)
        return EXIT_ERROR
    except KeyboardInterrupt:
        return EXIT_INTERRUPTED
    except BrokenPipeError:
        _silence_stdout()
        return EXIT_BROKEN_PIPE


def tui_main(argv: Sequence[str] | None = None) -> int:
    """The ``ladybug4j-tui`` command: ``ladybug4j DB_PATH --tui`` with the same options."""
    return main(argv, tui_command=True)
