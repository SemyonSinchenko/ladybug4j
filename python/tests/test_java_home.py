"""The pre-start checks over fake JAVA_HOME trees; no JVM and no process is involved."""

from __future__ import annotations

import os
from pathlib import Path

import pytest

from ladybug4j import _java_home
from ladybug4j.errors import JvmError

VECTOR_MODULES = "java.base java.logging jdk.incubator.vector"


def fake_jdk(root: Path, version: str = "25.0.1", modules: str = VECTOR_MODULES, libjvm: bool = True, release: bool = True) -> Path:
    if libjvm:
        (root / "lib/server").mkdir(parents=True)
        (root / "lib/server/libjvm.so").write_bytes(b"")
    if release:
        root.mkdir(parents=True, exist_ok=True)
        (root / "release").write_text(f'IMPLEMENTOR="Test"\nJAVA_VERSION="{version}"\nMODULES="{modules}"\n')
    return root


@pytest.fixture
def jar_directory(tmp_path: Path) -> Path:
    directory = tmp_path / "jars"
    directory.mkdir()
    (directory / "ladybug4j-0.1.0-all.jar").write_bytes(b"")
    return directory


def failure(environ, jar_directory) -> JvmError:
    with pytest.raises(JvmError) as raised:
        _java_home.check(environ, jar_directory)
    return raised.value


def test_unset_java_home(jar_directory):
    error = failure({}, jar_directory)
    assert error.code == "LBJ-python-java-home-unset"
    assert "JAVA_HOME" in error.message and "JDK 25" in error.message
    assert failure({"JAVA_HOME": ""}, jar_directory).code == "LBJ-python-java-home-unset"


def test_missing_release_file(tmp_path, jar_directory):
    home = fake_jdk(tmp_path / "jdk", release=False)
    error = failure({"JAVA_HOME": str(home)}, jar_directory)
    assert error.code == "LBJ-python-java-home-invalid"
    assert str(home / "release") in error.message


def test_missing_libjvm(tmp_path, jar_directory):
    home = fake_jdk(tmp_path / "jdk", libjvm=False)
    error = failure({"JAVA_HOME": str(home)}, jar_directory)
    assert error.code == "LBJ-python-java-home-invalid"
    assert str(home / "lib/server/libjvm.so") in error.message


@pytest.mark.parametrize("version", ["21.0.5", "26", "1.8.0_412"])
def test_wrong_java_version(tmp_path, jar_directory, version):
    home = fake_jdk(tmp_path / "jdk", version=version)
    error = failure({"JAVA_HOME": str(home)}, jar_directory)
    assert error.code == "LBJ-python-java-version"
    assert f"Java {version}" in error.message and "feature release 25" in error.message
    assert "UnsupportedClassVersionError" not in error.message


def test_a_runtime_without_the_vector_module_is_accepted(tmp_path, jar_directory):
    home = fake_jdk(tmp_path / "jdk", modules="java.base java.logging")
    runtime = _java_home.check({"JAVA_HOME": str(home)}, jar_directory)
    assert not runtime.vector_module
    assert _java_home.check({"JAVA_HOME": str(fake_jdk(tmp_path / "full"))}, jar_directory).vector_module


@pytest.mark.parametrize(("platform_name", "machine"), [("darwin", "x86_64"), ("linux", "aarch64")])
def test_unsupported_platform(tmp_path, jar_directory, monkeypatch, platform_name, machine):
    home = fake_jdk(tmp_path / "jdk")
    monkeypatch.setattr(_java_home.sys, "platform", platform_name)
    monkeypatch.setattr(_java_home.platform, "machine", lambda: machine)
    error = failure({"JAVA_HOME": str(home)}, jar_directory)
    assert error.code == "LBJ-python-platform"
    assert platform_name in error.message and machine in error.message


def test_missing_vendored_jar(tmp_path):
    home = fake_jdk(tmp_path / "jdk")
    empty = tmp_path / "jars"
    empty.mkdir()
    error = failure({"JAVA_HOME": str(home)}, empty)
    assert error.code == "LBJ-python-jar-missing"
    assert str(empty) in error.message and "./gradlew vendorPythonJar" in error.message


def test_the_toolchain_jdk_passes():
    runtime = _java_home.check(os.environ)
    assert runtime.libjvm.is_file()
    assert runtime.jar.name.startswith("ladybug4j-") and runtime.jar.name.endswith("-all.jar")


def test_without_the_vector_module_the_jvm_starts_without_it(tmp_path):
    import zipfile

    from ladybug4j import _jvm

    jar = tmp_path / "ladybug4j-0-all.jar"
    with zipfile.ZipFile(jar, "w") as archive:
        archive.writestr(
            _jvm.JVM_OPTIONS_RESOURCE,
            "--add-modules=jdk.incubator.vector\n--enable-native-access=ALL-UNNAMED\n"
            "--add-opens=java.base/java.nio=ALL-UNNAMED\n",
        )
    full = _java_home.JavaRuntime(tmp_path, tmp_path / "libjvm.so", jar, vector_module=True)
    plain = _java_home.JavaRuntime(tmp_path, tmp_path / "libjvm.so", jar, vector_module=False)
    assert _jvm.launch_jvm_options(full) == _jvm.required_jvm_options(jar)
    assert _jvm.launch_jvm_options(plain) == [
        "--enable-native-access=ALL-UNNAMED",
        "--add-opens=java.base/java.nio=ALL-UNNAMED",
    ]
