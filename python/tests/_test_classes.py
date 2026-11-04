"""Java test-support classes on the embedded JVM's class path, for tests only.

The ``pythonTest`` Gradle task copies the Java test classes the suite needs (the nested result
stream producer) into a directory and names it in ``LADYBUG4J_TEST_CLASSES``. :func:`install`
wraps ``jpype.startJVM`` so every JVM this process starts, through ``ladybug4j.start``, also
loads that directory, from the same class loader as the vendored jar. The package itself never
sees the directory; the fat jar never contains the classes.
"""

from __future__ import annotations

import os
from pathlib import Path

REPOSITORY = Path(__file__).resolve().parents[2]
VARIABLE = "LADYBUG4J_TEST_CLASSES"


def directory() -> Path:
    """The test-support class directory: the variable's value, else the Gradle task's output."""
    return Path(os.environ.get(VARIABLE) or REPOSITORY / "build/python/test-classes")


def install() -> None:
    """Appends :func:`directory` to the class path of the next ``jpype.startJVM``; idempotent."""
    import jpype

    if getattr(jpype.startJVM, "_ladybug4j_test_classes", False):
        return
    original = jpype.startJVM

    def start(*args, classpath=None, **kwargs):
        if classpath is not None and directory().is_dir():
            classpath = [*classpath, str(directory())]
        return original(*args, classpath=classpath, **kwargs)

    start._ladybug4j_test_classes = True
    jpype.startJVM = start
