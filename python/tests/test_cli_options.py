"""Console command options: the mapping table, validation messages, and help, without a JVM.

Every test here runs the parser in-process and checks that no JVM was started by it.
"""

from __future__ import annotations

import dataclasses
import io
from collections.abc import Callable
from pathlib import Path

import pytest

from conftest import BENCHMARK_DB
from ladybug4j import _bridge, _memory, cli

MIB = 1 << 20
GIB = 1 << 30


class Terminal(io.StringIO):
    def isatty(self) -> bool:
        return True


@pytest.fixture(autouse=True)
def no_jvm_start():
    before = _bridge.jvm_started()
    yield
    assert _bridge.jvm_started() == before


def parse(*options: str, stdout=None) -> cli.CliConfig:
    return cli.parse_args([str(BENCHMARK_DB), "-c", "RETURN 1", *options], stdout or io.StringIO())


def run(capsys, *argv: str) -> tuple[int, str, str]:
    status = cli.main(list(argv))
    captured = capsys.readouterr()
    return status, captured.out, captured.err


def invalid(capsys, *options: str, query: tuple[str, ...] = ("-c", "RETURN 1")) -> str:
    status, out, err = run(capsys, str(BENCHMARK_DB), *query, *options)
    assert status == 2
    assert out == ""
    lines = err.splitlines()
    assert len(lines) == 1 and lines[0].startswith("LBJ-python-invalid-argument: "), err
    return lines[0]


def mapping(tmp_path: Path) -> dict[str, tuple[list[str], Callable]]:
    """Per option of the table: a valid command line and the configuration change it makes."""

    def start(config, **changes):
        return dataclasses.replace(config, start=dataclasses.replace(config.start, **changes))

    return {
        "--max-memory": (["--max-memory", "1GiB"], lambda c: start(c, max_memory=GIB)),
        "--threads": (["--threads", "3"], lambda c: dataclasses.replace(c, threads=3)),
        "--codegen": (["--codegen", "interpreted"], lambda c: dataclasses.replace(c, codegen="interpreted")),
        "--spill-dir": (["--spill-dir", str(tmp_path)], lambda c: dataclasses.replace(c, spill_dir=tmp_path)),
        "--max-spill": (
            ["--spill-dir", str(tmp_path), "--max-spill", "1G"],
            lambda c: dataclasses.replace(c, spill_dir=tmp_path, max_spill=GIB),
        ),
        "--log-dir": (
            ["--log-dir", str(tmp_path / "logs")],
            lambda c: start(c, log_directory=tmp_path / "logs"),
        ),
        "--log-level": (["--log-level", "DEBUG"], lambda c: start(c, log_level="DEBUG")),
        "--jvm-arg": (
            ["--jvm-arg", "-XX:+UseZGC", "--jvm-arg", "-Dx=1"],
            lambda c: start(c, jvm_options=("-XX:+UseZGC", "-Dx=1")),
        ),
        "--output": (["--output", "csv"], lambda c: dataclasses.replace(c, output="csv")),
        "--max-rows": (["--max-rows", "500"], lambda c: dataclasses.replace(c, max_rows=500)),
    }


# Options that apply only to the terminal interface, and those it rejects.
TUI_ONLY = {"--max-rows"}


def parse_tui(*options: str) -> cli.CliConfig:
    return cli.parse_args([str(BENCHMARK_DB), "--tui", *options], io.StringIO())


def test_every_option_maps_to_exactly_its_setting(tmp_path):
    baseline = parse()
    assert (baseline.threads, baseline.codegen, baseline.output) == (None, None, "table")
    assert (baseline.tui, baseline.max_rows) == (False, 10_000)
    assert baseline.start.max_memory == _memory.default_limit(_memory.physical_memory())
    tui_baseline = parse_tui()
    assert tui_baseline == dataclasses.replace(baseline, query=None, tui=True)
    cases = mapping(tmp_path)
    assert set(cases) == {option.flag for option in cli.OPTIONS}, "every table row needs a mapping case"
    for flag, (options, expected) in cases.items():
        if flag in TUI_ONLY:
            assert parse_tui(*options) == expected(tui_baseline), flag
        else:
            assert parse(*options) == expected(baseline), flag
        if flag not in cli.NOT_FOR_TUI and flag not in TUI_ONLY:
            assert parse_tui(*options) == expected(tui_baseline), flag


def test_the_options_are_the_specified_set():
    assert [option.flag for option in cli.OPTIONS] == [
        "--max-memory",
        "--threads",
        "--codegen",
        "--spill-dir",
        "--max-spill",
        "--log-dir",
        "--log-level",
        "--jvm-arg",
        "--output",
        "--max-rows",
    ]


@pytest.mark.parametrize("text", ["4GiB", "4g", "4294967296"])
def test_memory_suffixes(text):
    if _memory.physical_memory() < 4 * GIB:
        pytest.skip("needs 4 GiB of physical memory")
    assert parse("--max-memory", text).start.max_memory == 4 * GIB


@pytest.mark.parametrize("text", ["4.5G", "-1G", "4GB", "99999999999T"])
def test_a_malformed_size_names_the_option_and_the_forms(capsys, text):
    line = invalid(capsys, "--max-memory", text)
    assert "--max-memory" in line and _memory.SIZE_FORMS in line


def test_a_limit_above_physical_memory(capsys):
    physical = _memory.physical_memory()
    line = invalid(capsys, "--max-memory", str(physical + 1))
    assert "--max-memory" in line and str(physical + 1) in line and f"{physical} bytes of physical" in line


def test_a_limit_whose_budget_is_below_the_minimum(capsys):
    line = invalid(capsys, "--max-memory", "447MiB")
    assert "--max-memory" in line and "smallest accepted limit is 469762048 bytes (448 MiB)" in line


@pytest.mark.parametrize("text", ["0", "-1", "two", "1.5", ""])
def test_invalid_threads(capsys, text):
    assert "--threads" in invalid(capsys, "--threads", text)


@pytest.mark.parametrize(
    ("flag", "text"), [("--codegen", "fast"), ("--codegen", "EAGER"), ("--output", "xml"), ("--log-level", "TRACE")]
)
def test_invalid_choices(capsys, flag, text):
    assert flag in invalid(capsys, flag, text)


@pytest.mark.parametrize("argument", ["-Xmx2g", "-Xms1g", "-XX:MaxDirectMemorySize=1g", "-XX:MaxRAMPercentage=50"])
def test_a_memory_jvm_argument_points_to_max_memory(capsys, argument):
    line = invalid(capsys, "--jvm-arg", argument)
    assert repr(argument) in line and "--max-memory" in line


@pytest.mark.parametrize("argument", ["-cp", "-Djava.class.path=x", "--class-path=x", "-Xrs", "--enable-native-access=x"])
def test_a_managed_jvm_argument_is_rejected(capsys, argument):
    assert repr(argument) in invalid(capsys, "--jvm-arg", argument)


def test_a_spill_directory_that_is_a_file(capsys, tmp_path):
    regular = tmp_path / "file"
    regular.write_text("x")
    assert "--spill-dir" in invalid(capsys, "--spill-dir", str(regular))
    assert "--spill-dir" in invalid(capsys, "--spill-dir", str(regular / "below"))


def test_a_missing_spill_directory_is_accepted_and_not_created(tmp_path):
    missing = tmp_path / "a" / "b"
    assert parse("--spill-dir", str(missing)).spill_dir == missing
    assert not (tmp_path / "a").exists()


def test_an_invalid_spill_quota(capsys, tmp_path):
    assert "--max-spill" in invalid(capsys, "--spill-dir", str(tmp_path), "--max-spill", "lots")


def test_a_spill_quota_needs_a_spill_directory(capsys):
    message = invalid(capsys, "--max-spill", "1G")
    assert "--max-spill" in message and "--spill-dir" in message


def test_arrow_output_to_a_terminal():
    with pytest.raises(cli.Ladybug4jError) as raised:
        parse("--output", "arrow", stdout=Terminal())
    assert raised.value.code == "LBJ-python-invalid-argument"
    assert "redirect" in raised.value.message
    assert parse("--output", "arrow").output == "arrow"


def test_the_repl_rejects_arrow_output(capsys):
    assert "-c or -f" in invalid(capsys, "--output", "arrow", query=())


def test_both_c_and_f_is_a_usage_error(capsys):
    status, out, err = run(capsys, str(BENCHMARK_DB), "-c", "RETURN 1", "-f", "query.cypher")
    assert status == 2 and out == ""
    assert err.startswith("usage: ladybug4j") and "not allowed with argument" in err


def test_help_lists_every_option_with_its_people_text_and_default(capsys):
    status, out, err = run(capsys, "--help")
    assert status == 0 and err == ""
    text = " ".join(out.split())
    for option in cli.OPTIONS:
        entry = f"{option.flag} {option.metavar} {option.help_text}"
        assert entry in text, entry
        assert option.target not in text, option.target
    assert "-XX:" not in text and "→" not in text
    spill = [option for option in cli.OPTIONS if option.flag in ("--spill-dir", "--max-spill")]
    assert len(spill) == 2 and not any("not used yet" in option.help for option in spill)
    assert "--spill-dir" in spill[1].help
    assert "examples:" in text


def test_a_missing_database_path_is_a_usage_error(capsys):
    status, _, err = run(capsys)
    assert status == 2 and "DB_PATH" in err


@pytest.mark.parametrize("mode", [("-c", "RETURN 1"), ("-f", "query.cypher")])
def test_tui_with_a_query_is_a_usage_error(capsys, mode):
    status, out, err = run(capsys, str(BENCHMARK_DB), "--tui", *mode)
    assert status == 2 and out == ""
    assert err.startswith("usage: ladybug4j") and "not allowed with argument" in err


def test_tui_with_an_output_format_names_output(capsys):
    line = invalid(capsys, "--output", "table", query=("--tui",))
    assert "--output" in line and "--tui" in line


def test_max_rows_without_tui(capsys):
    assert "--max-rows applies only to --tui" in invalid(capsys, "--max-rows", "500")
    assert "--max-rows applies only to --tui" in invalid(capsys, "--max-rows", "500", query=())


@pytest.mark.parametrize("text", ["0", "-1", "two", "1.5", ""])
def test_invalid_max_rows(capsys, text):
    assert "--max-rows" in invalid(capsys, "--max-rows", text, query=("--tui",))


def test_without_textual_tui_names_the_extra(capsys, monkeypatch):
    import importlib.util

    real_find_spec = importlib.util.find_spec
    monkeypatch.setattr(importlib.util, "find_spec", lambda name, *args: None if name == "textual" else real_find_spec(name, *args))
    status, out, err = run(capsys, str(BENCHMARK_DB), "--tui")
    assert status == 2 and out == ""
    lines = err.splitlines()
    assert len(lines) == 1 and lines[0].startswith("LBJ-python-optional-dependency: ")
    assert "ladybug4j[tui]" in lines[0]


def test_tui_command_help_comes_from_the_same_table(capsys):
    status = cli.tui_main(["--help"])
    out, err = capsys.readouterr()
    assert status == 0 and err == ""
    assert out.startswith("usage: ladybug4j-tui")
    text = " ".join(out.split())
    for option in cli.OPTIONS:
        entry = f"{option.flag} {option.metavar} {option.help_text}"
        if option.flag in cli.NOT_FOR_TUI:
            assert option.flag not in text
        else:
            assert entry in text, entry
        assert option.target not in text, option.target
    for flag in ("-c QUERY", "-f FILE", "--tui "):
        assert flag not in text


@pytest.mark.parametrize("arguments", [["-c", "RETURN 1"], ["-f", "query.cypher"], ["--tui"], ["--output", "csv"]])
def test_tui_command_rejects_query_options(capsys, arguments):
    status = cli.tui_main([str(BENCHMARK_DB), *arguments])
    out, err = capsys.readouterr()
    assert status == 2 and out == ""
    assert err.startswith("usage: ladybug4j-tui") and "unrecognized arguments" in err


def test_tui_command_equals_the_tui_mode():
    options = ["--max-rows", "500", "--threads", "2", "--log-level", "DEBUG"]
    assert cli.parse_args([str(BENCHMARK_DB), *options], io.StringIO(), tui_command=True) == parse_tui(*options)


def test_help_lists_tui_and_max_rows(capsys):
    status, out, _ = run(capsys, "--help")
    text = " ".join(out.split())
    assert status == 0 and "--tui" in text and "--max-rows N most rows the terminal interface shows of each result (default: 10000)" in text
    assert "TUI result row cap" not in text
