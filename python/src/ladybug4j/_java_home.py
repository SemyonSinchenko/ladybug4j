"""Checks, before any JVM starts, that the platform, ``JAVA_HOME``, and the vendored jar fit.

Only files are read: no process is started and no JVM is loaded. The JDK publishes its
version and module list in ``$JAVA_HOME/release`` for exactly this purpose.
"""

from __future__ import annotations

import os
import platform
import sys
from collections.abc import Mapping
from dataclasses import dataclass
from pathlib import Path

from .errors import JvmError

REQUIRED_FEATURE_RELEASE = 25
VECTOR_MODULE = "jdk.incubator.vector"
JAR_DIRECTORY = Path(__file__).resolve().parent / "jars"
JAR_PATTERN = "ladybug4j-*-all.jar"
VENDOR_TASK = "./gradlew vendorPythonJar"


@dataclass(frozen=True)
class JavaRuntime:
    """A checked JDK and the vendored jar to start it with."""

    java_home: Path
    libjvm: Path
    jar: Path


def check(environ: Mapping[str, str] = os.environ, jar_directory: Path = JAR_DIRECTORY) -> JavaRuntime:
    """The checked runtime, or the :class:`JvmError` of the first failed check."""
    check_platform()
    java_home_text = environ.get("JAVA_HOME", "")
    if not java_home_text:
        raise JvmError(
            "LBJ-python-java-home-unset",
            f"JAVA_HOME is not set; it must point to a JDK {REQUIRED_FEATURE_RELEASE} installation",
        )
    java_home = Path(java_home_text)
    release = java_home / "release"
    libjvm = java_home / "lib" / "server" / "libjvm.so"
    for required in (release, libjvm):
        if not required.is_file():
            raise JvmError(
                "LBJ-python-java-home-invalid",
                f"JAVA_HOME {java_home} is not a JDK installation: {required} is missing; "
                f"JAVA_HOME must point to a JDK {REQUIRED_FEATURE_RELEASE} installation",
            )
    properties = _release_properties(release)
    version = properties.get("JAVA_VERSION", "")
    if _feature_release(version) != REQUIRED_FEATURE_RELEASE:
        raise JvmError(
            "LBJ-python-java-version",
            f"JAVA_HOME {java_home} is Java {version or 'of unknown version'}; "
            f"Ladybug4j requires Java feature release {REQUIRED_FEATURE_RELEASE}",
        )
    if VECTOR_MODULE not in properties.get("MODULES", "").split():
        raise JvmError(
            "LBJ-python-vector-module-missing",
            f"the Java {version} runtime at {java_home} does not contain the {VECTOR_MODULE} "
            f"module, which Ladybug4j requires; use a full JDK {REQUIRED_FEATURE_RELEASE}",
        )
    return JavaRuntime(java_home, libjvm, vendored_jar(jar_directory))


def check_platform() -> None:
    """Raises ``LBJ-python-platform`` unless this is little-endian x86-64 Linux."""
    machine = platform.machine()
    if sys.platform != "linux" or machine not in {"x86_64", "AMD64"} or sys.byteorder != "little":
        raise JvmError(
            "LBJ-python-platform",
            f"the platform is {sys.platform} {machine} {sys.byteorder}-endian; "
            f"Ladybug4j supports only little-endian x86-64 Linux",
        )


def vendored_jar(jar_directory: Path = JAR_DIRECTORY) -> Path:
    """The one vendored jar, or ``LBJ-python-jar-missing``."""
    jars = sorted(jar_directory.glob(JAR_PATTERN))
    if len(jars) != 1:
        found = ", ".join(jar.name for jar in jars) or "none"
        raise JvmError(
            "LBJ-python-jar-missing",
            f"expected exactly one {JAR_PATTERN} in {jar_directory}, found {found}; "
            f"build and vendor it with {VENDOR_TASK}",
        )
    return jars[0]


def _release_properties(release: Path) -> dict[str, str]:
    properties = {}
    for line in release.read_text(encoding="utf-8", errors="replace").splitlines():
        key, sep, value = line.partition("=")
        if sep:
            properties[key.strip()] = value.strip().strip('"')
    return properties


def _feature_release(version: str) -> int | None:
    """The feature release of a ``JAVA_VERSION`` value: ``25.0.1`` is 25, ``1.8.0_412`` is 8."""
    parts = version.split(".")
    try:
        first = int(parts[0])
        return int(parts[1]) if first == 1 and len(parts) > 1 else first
    except ValueError:
        return None
