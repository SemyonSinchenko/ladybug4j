"""Starting the JVM: options, fixed configuration, start failures, and per-process logs.

Tests may use JPype directly to inspect the JVM; the layering rule covers package modules
only. Scenarios that need a fresh process run in a child interpreter, which must write
nothing to its standard error.
"""

from __future__ import annotations

from pathlib import Path

import _child
import _test_classes
import pytest

import ladybug4j
from conftest import BENCHMARK_DB, SESSION_MAX_MEMORY, memory_budget
from ladybug4j import _java_home, _jvm, _memory

MIB = 1 << 20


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
    for managed in ("-Xrs", "-Xlog:disable"):
        assert managed in arguments
    assert any(argument.startswith("-XX:ErrorFile=" + str(jvm)) for argument in arguments)
    class_path = str(jpype.JClass("java.lang.System").getProperty("java.class.path")).split(":")
    # JPype always appends its own support jar after the caller's class path; between them only
    # the suite's Java test-support classes (see _test_classes), never anything of the package.
    support = [str(_test_classes.directory())] if _test_classes.directory().is_dir() else []
    assert class_path[0] == str(jar)
    assert class_path[1:-1] == support
    assert Path(class_path[-1]).name == "org.jpype.jar"


def test_the_jvm_is_sized_from_the_process_memory_limit(jvm):
    arguments = input_arguments()
    parts = _memory.split(SESSION_MAX_MEMORY)
    assert (parts.heap, parts.data_budget) == (512 * MIB, 1408 * MIB)
    heap = arguments.index(f"-Xmx{parts.heap}")
    direct = arguments.index(f"-XX:MaxDirectMemorySize={parts.data_budget}")
    required = [arguments.index(option) for option in _jvm.required_jvm_options(_java_home.vendored_jar())]
    assert max(required) < heap < direct < arguments.index("-Xrs")
    assert _jvm.data_budget() == parts.data_budget
    with ladybug4j.Database(BENCHMARK_DB) as database:
        assert memory_budget(database) == parts.data_budget


SPLIT_SCRIPT = """
    import json, sys, jpype
    import ladybug4j
    from conftest import memory_budget
    ladybug4j.start(log_directory=sys.argv[1], max_memory="4GiB", jvm_options=["-XX:+UseSerialGC", "-Dx=1"])
    bean = jpype.JClass("java.lang.management.ManagementFactory").getRuntimeMXBean()
    with ladybug4j.Database(sys.argv[2]) as database:
        budget = memory_budget(database)
    print(json.dumps({"arguments": [str(a) for a in bean.getInputArguments()], "budget": budget}))
    """


def test_a_start_with_four_gib_splits_it(tmp_path):
    report = _child.report(
        _child.run(SPLIT_SCRIPT, str(tmp_path), str(BENCHMARK_DB), env=child_environment())
    )
    arguments = report["arguments"]
    assert report["budget"] == 3_087_007_744
    heap = arguments.index("-Xmx1073741824")
    direct = arguments.index("-XX:MaxDirectMemorySize=3087007744")
    assert heap < direct < arguments.index("-XX:+UseSerialGC") < arguments.index("-Dx=1")
    assert len([a for a in arguments if a.startswith("-Xmx")]) == 1


def child_environment() -> dict[str, str]:
    """The environment with the tests directory importable, for children that use conftest."""
    import os

    tests = str(Path(__file__).resolve().parent)
    path = os.environ.get("PYTHONPATH", "")
    return {**os.environ, "PYTHONPATH": tests + (os.pathsep + path if path else "")}


@pytest.mark.parametrize(
    "option",
    [
        "-Xmx2g",
        "-Xms1g",
        "-XX:MaxHeapSize=1g",
        "-XX:InitialHeapSize=1g",
        "-XX:MaxDirectMemorySize=1g",
        "-XX:MaxRAM=4g",
        "-XX:MaxRAMPercentage=50",
        "-XX:MaxRAMFraction=2",
        "-XX:InitialRAMPercentage=5",
        "-XX:MinRAMPercentage=5",
    ],
)
def test_a_memory_sizing_option_is_rejected(option):
    with pytest.raises(ladybug4j.Ladybug4jError) as raised:
        ladybug4j.start(jvm_options=[option])
    assert raised.value.code == "LBJ-python-invalid-argument"
    assert option in raised.value.message
    assert "max_memory (--max-memory)" in raised.value.message


@pytest.mark.parametrize("max_memory", [448 * MIB - 1, "447MiB", 0])
def test_a_limit_too_small_is_rejected_before_the_start(max_memory):
    configuration = _jvm._state.configuration
    with pytest.raises(ladybug4j.Ladybug4jError) as raised:
        ladybug4j.start(max_memory=max_memory)
    assert raised.value.code == "LBJ-python-invalid-argument"
    assert "smallest accepted limit is 469762048 bytes" in raised.value.message
    assert _jvm._state.configuration == configuration


def test_a_limit_above_physical_memory_is_rejected_before_the_start():
    configuration = _jvm._state.configuration
    physical = _memory.physical_memory()
    with pytest.raises(ladybug4j.Ladybug4jError) as raised:
        ladybug4j.start(max_memory=physical + 1)
    assert raised.value.code == "LBJ-python-invalid-argument"
    assert f"requests {physical + 1} bytes" in raised.value.message
    assert f"{physical} bytes of physical memory" in raised.value.message
    assert _jvm._state.configuration == configuration


@pytest.mark.parametrize("max_memory", [1.5, True, -1, "4.5G", b"4G"])
def test_a_malformed_limit_is_rejected(max_memory):
    with pytest.raises(ladybug4j.Ladybug4jError) as raised:
        ladybug4j.start(max_memory=max_memory)
    assert raised.value.code == "LBJ-python-invalid-argument"


def test_a_second_start_with_the_same_configuration_does_nothing(jvm):
    configuration = _jvm._state.configuration
    version = ladybug4j.start(
        configuration.log_directory, configuration.log_level, configuration.jvm_options, configuration.max_memory
    )
    assert version == "0.1.0"
    assert _jvm.log_directory() == jvm


@pytest.mark.parametrize(
    "change",
    [
        {"log_level": "DEBUG"},
        {"jvm_options": ["-Xss2m"]},
        {"log_directory": "elsewhere"},
        {"max_memory": SESSION_MAX_MEMORY + (1 << 30)},
        {"max_memory": None},
    ],
)
def test_a_start_with_another_configuration_fails(jvm, change):
    configuration = _jvm._state.configuration
    arguments = {
        "log_directory": configuration.log_directory,
        "log_level": configuration.log_level,
        "jvm_options": configuration.jvm_options,
        "max_memory": configuration.max_memory,
        **change,
    }
    with pytest.raises(ladybug4j.JvmError) as raised:
        ladybug4j.start(**arguments)
    assert raised.value.code == "LBJ-python-jvm-already-started"
    assert configuration.describe() in raised.value.message
    assert _jvm._state.configuration == configuration


@pytest.mark.parametrize(
    "option", ["-cp", "-classpath", "--class-path=x", "-Djava.class.path=x", "-Xrs", "-Xlog:gc", "--enable-native-access=x"]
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
            ladybug4j.start(log_directory=sys.argv[1], jvm_options=["-XX:+Ladybug4jNoSuchOption"])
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
    assert "Unrecognized VM option 'Ladybug4jNoSuchOption'" in startup_log.read_text()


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
        from ladybug4j import _jvm, _memory
        with ladybug4j.Database(sys.argv[1]):
            import jpype
            System = jpype.JClass("java.lang.System")
            Level = jpype.JClass("java.lang.System$Logger$Level")
            probe = System.getLogger("io.github.semyonsinchenko.ladybug4j.probe")
            for level in ("DEBUG", "INFO"):
                probe.log(getattr(Level, level), "probe-" + level)
        default = _memory.default_limit(_memory.physical_memory())
        print(json.dumps({"default": _jvm._state.configuration.max_memory == default}))
        """,
        str(BENCHMARK_DB),
        cwd=tmp_path,
    )
    assert _child.report(outcome) == {"default": True}
    [directory] = (tmp_path / ".lb4j-logs").iterdir()
    log = (directory / "ladybug4j.log").read_text()
    # The default level keeps INFO records and drops DEBUG ones.
    assert "probe-INFO" in log and "probe-DEBUG" not in log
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
        # A JVM started through JNI has native access on the class path whatever the options say,
        # so the engine's platform check is the validation that fails: it reads os.arch.
        _jvm.required_jvm_options = lambda jar: [*published(jar), "-Dos.arch=aarch64"]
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
    assert "aarch64" in codes[0][1]
