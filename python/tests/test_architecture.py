"""Layering: only _bridge imports JPype, and it names only the client session and its exception."""

from __future__ import annotations

import ast
import shutil
from pathlib import Path

import ladybug4j

PACKAGE = Path(ladybug4j.__file__).parent
BRIDGE = "_bridge.py"
ALLOWED_CLASSES = {
    "io.github.semyonsinchenko.ladybug4j.main.client.ClientSession",
    "io.github.semyonsinchenko.ladybug4j.main.client.ClientException",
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
            for target in imported:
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
