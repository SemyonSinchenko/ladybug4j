"""Shared helpers for the change-25 analysis scripts (stdlib only)."""

import os
import subprocess
import sys

CHANGE_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
REPO = os.path.abspath(os.path.join(CHANGE_DIR, "..", "..", ".."))
DATA = os.path.join(CHANGE_DIR, "data")
ROOT_PACKAGE = "io/github/semyonsinchenko/ladybug4j"
ROOT_PACKAGE_DOTS = ROOT_PACKAGE.replace("/", ".")
JDK_BIN = "/usr/lib/jvm/temurin-25-jdk-amd64/bin"

MODULES = [
    "common", "parser", "binder", "catalog", "function", "planner", "optimizer",
    "storage", "transaction", "expression", "processor", "graph", "main", "tools",
    "codegen", "spike",
]
SOURCE_SETS = ["main", "test", "testFixtures", "jmh"]


def commit():
    out = subprocess.run(
        ["git", "-C", REPO, "rev-parse", "HEAD"],
        capture_output=True, text=True, check=True, timeout=30,
    )
    return out.stdout.strip()


def header(command):
    return f"# commit: {commit()}\n# command: {command}\n"


def write_tsv(name, command, columns, rows):
    path = os.path.join(DATA, name)
    with open(path, "w", encoding="utf-8") as out:
        out.write(header(command))
        out.write("\t".join(columns) + "\n")
        for row in rows:
            out.write("\t".join(str(cell) for cell in row) + "\n")
    return path


def java_files(module, source_set):
    base = os.path.join(REPO, module, "src", source_set, "java")
    result = []
    for directory, _, files in os.walk(base):
        for name in files:
            if name.endswith(".java"):
                result.append(os.path.join(directory, name))
    return sorted(result)


def package_of(path, module, source_set):
    base = os.path.join(REPO, module, "src", source_set, "java")
    relative = os.path.relpath(os.path.dirname(path), base)
    return relative.replace(os.sep, ".")


def short_package(package):
    if package.startswith(ROOT_PACKAGE_DOTS + "."):
        return package[len(ROOT_PACKAGE_DOTS) + 1:]
    if package == ROOT_PACKAGE_DOTS:
        return "(root)"
    return package


def classes_dir(module, source_set):
    return os.path.join(REPO, module, "build", "classes", "java", source_set)


def run(args, timeout=300):
    result = subprocess.run(args, capture_output=True, text=True, timeout=timeout)
    if result.returncode != 0:
        sys.stderr.write(result.stderr)
        raise SystemExit(f"command failed: {' '.join(args[:3])} ...")
    return result.stdout


def main_sources():
    """(module, path) for every main-source Java file."""
    return [(m, p) for m in MODULES for p in java_files(m, "main")]


def rel(path):
    return os.path.relpath(path, REPO)
