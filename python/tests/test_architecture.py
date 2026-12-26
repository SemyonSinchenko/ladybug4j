"""Layering: only _bridge imports JPype, and it names only the client session and its exception;
the console command and its writers never reach the bridge; the TUI uses only the public API."""

from __future__ import annotations

import ast
import shutil
from pathlib import Path

import pytest

import ladybug4j

PACKAGE = Path(ladybug4j.__file__).parent
BRIDGE = "_bridge.py"
# Thin layers over the public API that must not reach the bridge.
BRIDGE_FREE = ("cli.py", "_output.py", "_values.py")
# The TUI imports only `ladybug4j`, names of `ladybug4j.__all__`, and its own modules.
TUI = "tui/"
PUBLIC = set(ladybug4j.__all__)
ALLOWED_CLASSES = {
    "io.github.semyonsinchenko.ladybug4j.main.client.ClientSession",
    "io.github.semyonsinchenko.ladybug4j.api.ClientException",
    # JPype's own reference queue, stopped at interpreter exit because the JVM outlives it.
    "org.jpype.ref.JPypeReferenceQueue",
}


def violations(package: Path) -> list[str]:
    found = []
    for module in sorted(package.rglob("*.py")):
        name = module.relative_to(package).as_posix()
        tree = ast.parse(module.read_text(encoding="utf-8"), filename=name)
        for node in ast.walk(tree):
            imported = []
            if isinstance(node, ast.Import):
                imported = [alias.name for alias in node.names]
            elif isinstance(node, ast.ImportFrom) and node.module:
                imported = [node.module]
            if name.startswith(TUI):
                found += tui_violations(name, node)
            if name in BRIDGE_FREE and isinstance(node, ast.ImportFrom):
                bridge_names = [alias.name for alias in node.names if alias.name == "_bridge"]
                if node.module in ("_bridge", "ladybug4j._bridge") or (node.module in (None, "ladybug4j") and bridge_names):
                    found.append(f"{name}:{node.lineno} imports the bridge")
            for target in imported:
                if name in BRIDGE_FREE and target == "ladybug4j._bridge":
                    found.append(f"{name}:{node.lineno} imports the bridge")
                root = target.split(".")[0]
                if root == "jpype" and name != BRIDGE:
                    found.append(f"{name}:{node.lineno} imports {target}")
                if root in ("java", "javax", "jdk") or target == "jpype.imports":
                    found.append(f"{name}:{node.lineno} imports Java through {target}")
            if name == BRIDGE and isinstance(node, ast.Call):
                function = node.func
                called = function.attr if isinstance(function, ast.Attribute) else getattr(function, "id", None)
                if called in ("JClass", "JPackage"):
                    literal = node.args[0] if len(node.args) == 1 and not node.keywords else None
                    if not (isinstance(literal, ast.Constant) and literal.value in ALLOWED_CLASSES):
                        shown = ast.unparse(node.args[0]) if node.args else "()"
                        found.append(f"{name}:{node.lineno} names the Java class {shown}")
    return found


def tui_violations(name: str, node: ast.AST) -> list[str]:
    """Imports of the package outside its public API by a TUI module; jpype and Java imports are
    reported by the package-wide rules."""
    private = []
    if isinstance(node, ast.Import):
        private = [
            alias.name
            for alias in node.names
            if alias.name.split(".")[0] == "ladybug4j" and alias.name != "ladybug4j" and not alias.name.startswith("ladybug4j.tui")
        ]
    elif isinstance(node, ast.ImportFrom):
        if node.level > 1:
            private = ["." * node.level + (node.module or ",".join(alias.name for alias in node.names))]
        elif node.level == 0 and node.module == "ladybug4j":
            private = [f"ladybug4j.{alias.name}" for alias in node.names if alias.name not in PUBLIC]
        elif node.level == 0 and node.module and node.module.startswith("ladybug4j.") and not node.module.startswith("ladybug4j.tui"):
            private = [node.module]
    return [f"{name}:{node.lineno} imports {target}, which is not the public API" for target in private]


def test_the_package_keeps_its_layering():
    assert violations(PACKAGE) == []


def planted(tmp_path: Path, module: str, text: str) -> Path:
    copy = tmp_path / "ladybug4j"
    shutil.copytree(PACKAGE, copy, ignore=shutil.ignore_patterns("jars", "__pycache__"))
    with open(copy / module, "a", encoding="utf-8") as file:
        file.write(text)
    return copy


def test_a_planted_jpype_import_fails(tmp_path):
    copy = planted(tmp_path, "query_result.py", "\nimport jpype\n")
    found = violations(copy)
    assert len(found) == 1 and found[0].startswith("query_result.py:") and "imports jpype" in found[0]


def test_a_planted_java_class_in_the_bridge_fails(tmp_path):
    copy = planted(tmp_path, BRIDGE, '\ndef _extra():\n    import jpype\n    return jpype.JClass("java.util.ArrayList")\n')
    assert violations(copy) == [f"{BRIDGE}:{len((copy / BRIDGE).read_text().splitlines())} names the Java class 'java.util.ArrayList'"]


@pytest.mark.parametrize("module", BRIDGE_FREE)
@pytest.mark.parametrize(
    "statement", ["from . import _bridge", "from ._bridge import call", "import ladybug4j._bridge", "from ladybug4j import _bridge"]
)
def test_a_planted_bridge_import_in_the_command_fails(tmp_path, module, statement):
    copy = planted(tmp_path, module, f"\n{statement}\n")
    found = violations(copy)
    assert len(found) == 1 and found[0].startswith(f"{module}:") and "imports the bridge" in found[0], found


@pytest.mark.parametrize(
    "statement",
    ["from ladybug4j import _bridge", "import jpype", "from .. import _jvm", "from ladybug4j.connection import Connection"],
)
def test_a_planted_private_import_in_the_tui_fails(tmp_path, statement):
    copy = planted(tmp_path, "tui/app.py", f"\n{statement}\n")
    line = len((copy / "tui/app.py").read_text().splitlines())
    found = violations(copy)
    assert len(found) == 1 and found[0].startswith(f"tui/app.py:{line} imports "), found
