"""Starting the JVM: options, fixed configuration, start failures, and per-process logs.

Tests may use JPype directly to inspect the JVM; the layering rule covers package modules
only. Scenarios that need a fresh process run in a child interpreter, which must write
nothing to its standard error.
"""

from __future__ import annotations

from pathlib import Path

import _child
import pytest

import ladybug4j
from conftest import BENCHMARK_DB
from ladybug4j import _java_home, _jvm


def input_arguments() -> list[str]:
    import jpype

    bean = jpype.JClass("java.lang.management.ManagementFactory").getRuntimeMXBean()
    return [str(argument) for argument in bean.getInputArguments()]


def test_the_jvm_has_every_required_option_and_the_vendored_jar(jvm):
    import jpype

    arguments = input_arguments()
    jar = _java_home.vendored_jar()
    for option in _jvm.required_jvm_options(jar):
        assert option in arguments
    for managed in ("-Xrs", "-Xlog:disable", "--sun-misc-unsafe-memory-access=allow"):
        assert managed in arguments
    assert any(argument.startswith("-XX:ErrorFile=" + str(jvm)) for argument in arguments)
    class_path = str(jpype.JClass("java.lang.System").getProperty("java.class.path")).split(":")
    # JPype always appends its own support jar after the caller's class path.
    assert class_path[0] == str(jar)
    assert [Path(entry).name for entry in class_path[1:]] == ["org.jpype.jar"]


def test_a_second_start_with_the_same_configuration_does_nothing(jvm):
    configuration = _jvm._state.configuration
    version = ladybug4j.start(configuration.log_directory, configuration.log_level, configuration.jvm_options)
    assert version == "0.1.0"
    assert _jvm.log_directory() == jvm


@pytest.mark.parametrize(
    "change", [{"log_level": "DEBUG"}, {"jvm_options": ["-Xss2m"]}, {"log_directory": "elsewhere"}]
)
def test_a_start_with_another_configuration_fails(jvm, change):
    configuration = _jvm._state.configuration
    arguments = {
        "log_directory": configuration.log_directory,
        "log_level": configuration.log_level,
        "jvm_options": configuration.jvm_options,
        **change,
    }
    with pytest.raises(ladybug4j.JvmError) as raised:
        ladybug4j.start(**arguments)
    assert raised.value.code == "LBJ-python-jvm-already-started"
    assert configuration.describe() in raised.value.message
    assert _jvm._state.configuration == configuration


@pytest.mark.parametrize(
    "option", ["-cp", "-classpath", "--class-path=x", "-Djava.class.path=x", "-Xrs", "-Xlog:gc", "--add-opens=a/b=c"]
)
def test_a_managed_or_class_path_option_is_rejected(option):
    with pytest.raises(ladybug4j.Ladybug4jError) as raised:
        ladybug4j.start(jvm_options=[option])
    assert raised.value.code == "LBJ-python-invalid-argument"
    assert option in raised.value.message


def test_an_unknown_level_is_rejected():
    with pytest.raises(ladybug4j.Ladybug4jError) as raised:
        ladybug4j.start(log_level="TRACE")
    assert raised.value.code == "LBJ-python-invalid-argument"


def test_a_jvm_started_by_other_code_is_refused():
    outcome = _child.run(
        """
        import json, os, jpype
        import ladybug4j
        jpype.startJVM(
            "--enable-native-access=ALL-UNNAMED",
            jvmpath=os.path.join(os.environ["JAVA_HOME"], "lib/server/libjvm.so"),
        )
        try:
            ladybug4j.start()
            print(json.dumps({"code": None}))
        except ladybug4j.Ladybug4jError as error:
            print(json.dumps({"code": error.code}))
        """
    )
    assert _child.report(outcome) == {"code": "LBJ-python-jvm-foreign"}


def test_an_option_the_jvm_rejects_fails_the_start_naming_the_startup_log(tmp_path):
    outcome = _child.run(
        """
        import json, sys
        import ladybug4j
        try:
            ladybug4j.start(log_directory=sys.argv[1], jvm_options=["-Xmx-1"])
            print(json.dumps({"code": None}))
        except ladybug4j.Ladybug4jError as error:
            print(json.dumps({"code": error.code, "message": error.message}))
        """,
        str(tmp_path),
    )
    report = _child.report(outcome)
    assert report["code"] == "LBJ-python-jvm-start-failed"
    [directory] = tmp_path.iterdir()
    startup_log = directory / "jvm-startup.log"
    assert str(startup_log) in report["message"]
    assert "Invalid maximum heap size: -Xmx-1" in startup_log.read_text()


def test_two_processes_write_into_their_own_directories(tmp_path):
    script = """
        import json, sys
        import ladybug4j
        ladybug4j.start(log_directory=sys.argv[1])
        from ladybug4j import _jvm
        print(json.dumps({"directory": str(_jvm.log_directory())}))
        """
    children = [_child.start(script, str(tmp_path)) for _ in range(2)]
    directories = {_child.report(child.finish())["directory"] for child in children}
    assert len(directories) == 2
    assert {path.name for path in tmp_path.iterdir()} == {Path(d).name for d in directories}
    for directory in directories:
        assert (Path(directory) / "ladybug4j.log").is_file()


LEVEL_SCRIPT = """
    import json, sys, jpype
    import ladybug4j
    ladybug4j.start(log_directory=sys.argv[1], log_level=sys.argv[2])
    System = jpype.JClass("java.lang.System")
    Level = jpype.JClass("java.lang.System$Logger$Level")
    probe = System.getLogger("io.github.semyonsinchenko.ladybug4j.probe")
    for level in ("DEBUG", "INFO", "WARNING"):
        probe.log(getattr(Level, level), "probe-" + level)
    from ladybug4j import _jvm
    print(json.dumps({"directory": str(_jvm.log_directory())}))
    """


@pytest.mark.parametrize(
    ("level", "present", "absent"),
    [("DEBUG", ["probe-DEBUG", "probe-INFO", "probe-WARNING"], []), ("WARNING", ["probe-WARNING"], ["probe-DEBUG", "probe-INFO"])],
)
def test_the_configured_level_filters_the_engine_log(tmp_path, level, present, absent):
    report = _child.report(_child.run(LEVEL_SCRIPT, str(tmp_path), level))
    log = (Path(report["directory"]) / "ladybug4j.log").read_text()
    for marker in present:
        assert marker in log
    for marker in absent:
        assert marker not in log


def test_an_open_without_start_logs_into_the_default_directory(tmp_path):
    outcome = _child.run(
        """
        import json, sys
        import ladybug4j
        with ladybug4j.Database(sys.argv[1]):
            pass
        print(json.dumps({}))
        """,
        str(BENCHMARK_DB),
        cwd=tmp_path,
    )
    assert _child.report(outcome) == {}
    [directory] = (tmp_path / ".lb4j-logs").iterdir()
    log = (directory / "ladybug4j.log").read_text()
    # Arrow's allocator logs at INFO when the first export loads it; nothing below INFO.
    assert " INFO " in log and " FINE " not in log
    assert {"jvm-startup.log", "jvm.log", "ladybug4j.log", "python.log", "java-stdout.log", "java-stderr.log"} <= {
        path.name for path in directory.iterdir()
    }


def test_a_failed_engine_validation_fails_the_start_and_every_open(tmp_path):
    outcome = _child.run(
        """
        import json, sys
        import ladybug4j
        from ladybug4j import _jvm
        published = _jvm.required_jvm_options
        _jvm.required_jvm_options = lambda jar: [o for o in published(jar) if not o.startswith("--add-opens")]
        codes = []
        for attempt in (lambda: ladybug4j.start(log_directory=sys.argv[1]), lambda: ladybug4j.Database(sys.argv[2])):
            try:
                attempt()
                codes.append(None)
            except ladybug4j.Ladybug4jError as error:
                codes.append([error.code, error.message])
        import jpype
        running_before = jpype.isJVMStarted()
        ladybug4j.shutdown()
        try:
            ladybug4j.Database(sys.argv[2])
            codes.append(None)
        except ladybug4j.Ladybug4jError as error:
            codes.append([error.code, error.message])
        print(json.dumps({"codes": codes, "running": [running_before, jpype.isJVMStarted()]}))
        """,
        str(tmp_path),
        str(BENCHMARK_DB),
    )
    report = _child.report(outcome)
    codes = report["codes"]
    assert [code for code, _ in codes] == ["LBJ-client-startup", "LBJ-client-startup", "LBJ-python-jvm-shut-down"]
    assert report["running"] == [True, False]
    assert "--add-opens=java.base/java.nio=ALL-UNNAMED" in codes[0][1]
