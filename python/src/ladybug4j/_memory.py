"""Process memory sizing: size parsing, container-aware physical memory, and the split.

The user states one process memory limit. The package divides it into the JVM heap, a
fixed reserve for the JVM's own overhead, and the data budget of the engine's
``MemoryManager``. Everything here reads files only, so every check runs before a JVM starts.
"""

from __future__ import annotations

import os
import re
import zipfile
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path

from .errors import Ladybug4jError

MIB = 1 << 20
GIB = 1 << 30
HEAP_MIN_BYTES = 256 * MIB
HEAP_MAX_BYTES = 8 * GIB
JVM_OVERHEAD_BYTES = 128 * MIB
# Mirrors Limits.DEFAULT_BUFFER_POOL_PERCENT_OF_PHYSICAL; a test checks it against the jar.
DEFAULT_PERCENT_OF_PHYSICAL = 80
CLIENT_LIMITS_RESOURCE = "io/github/semyonsinchenko/ladybug4j/main/client-limits"
# cgroup v1 reports "no limit" as a huge page-aligned number near 2^63.
_CGROUP_V1_UNLIMITED = 1 << 60
_INT64_MAX = (1 << 63) - 1

SIZE_FORMS = "a non-negative integer number of bytes, optionally with K, KiB, M, MiB, G, GiB, T, or TiB"
_SIZE = re.compile(r"([0-9]+)(|k|kib|m|mib|g|gib|t|tib)", re.IGNORECASE)
_SHIFTS = {"": 0, "k": 10, "kib": 10, "m": 20, "mib": 20, "g": 30, "gib": 30, "t": 40, "tib": 40}


def parse_size(text: str, name: str) -> int:
    """The bytes of ``text``, where every suffix is a power of 1024; ``name`` labels errors."""
    match = _SIZE.fullmatch(text) if isinstance(text, str) else None
    if match is None:
        raise Ladybug4jError("LBJ-python-invalid-argument", f"{name} {text!r} is not {SIZE_FORMS}")
    value = int(match.group(1)) << _SHIFTS[match.group(2).lower()]
    if value > _INT64_MAX:
        raise Ladybug4jError(
            "LBJ-python-invalid-argument",
            f"{name} {text!r} overflows a signed 64-bit byte count; expected {SIZE_FORMS}",
        )
    return value


@dataclass(frozen=True)
class Split:
    """One process memory limit divided into heap, JVM overhead, and data budget, in bytes."""

    limit: int
    heap: int
    overhead: int
    data_budget: int


def split(limit: int) -> Split:
    """The split of ``limit``; the data budget may be below the minimum, see :func:`check_limit`."""
    heap = min(max(limit // 4 // MIB * MIB, HEAP_MIN_BYTES), HEAP_MAX_BYTES)
    return Split(limit, heap, JVM_OVERHEAD_BYTES, limit - heap - JVM_OVERHEAD_BYTES)


def smallest_limit(min_budget: int) -> int:
    """The smallest process memory limit whose data budget is at least ``min_budget``."""
    return HEAP_MIN_BYTES + JVM_OVERHEAD_BYTES + min_budget


def check_limit(limit: int, physical: int, min_budget: int, name: str = "max_memory (--max-memory)") -> Split:
    """The split of ``limit``, or ``LBJ-python-invalid-argument`` if it does not fit."""
    if limit > physical:
        raise Ladybug4jError(
            "LBJ-python-invalid-argument",
            f"{name} requests {limit} bytes, more than the {physical} bytes of physical memory "
            f"available to this process",
        )
    parts = split(limit)
    if parts.data_budget < min_budget:
        raise Ladybug4jError(
            "LBJ-python-invalid-argument",
            f"{name} of {limit} bytes leaves a data budget of {parts.data_budget} bytes, below the "
            f"minimum of {min_budget} bytes; the smallest accepted limit is "
            f"{smallest_limit(min_budget)} bytes ({smallest_limit(min_budget) // MIB} MiB)",
        )
    return parts


def default_limit(physical: int, percent: int = DEFAULT_PERCENT_OF_PHYSICAL) -> int:
    """The default process memory limit: ``percent`` of ``physical``, rounded down."""
    return physical * percent // 100


def physical_memory(
    root: Path = Path("/"), sysconf: Callable[[str], int] = os.sysconf
) -> int:
    """The container-aware physical memory: the smallest of the machine's memory and the
    cgroup v2 and v1 limits under ``root`` that are set."""
    candidates = [sysconf("SC_PHYS_PAGES") * sysconf("SC_PAGE_SIZE")]
    v2 = _read(root / "sys/fs/cgroup/memory.max")
    if v2 is not None and v2 != "max":
        candidates.append(_cgroup_bytes(v2, root / "sys/fs/cgroup/memory.max"))
    v1 = _read(root / "sys/fs/cgroup/memory/memory.limit_in_bytes")
    if v1 is not None:
        value = _cgroup_bytes(v1, root / "sys/fs/cgroup/memory/memory.limit_in_bytes")
        if value < _CGROUP_V1_UNLIMITED:
            candidates.append(value)
    return min(candidates)


def _read(path: Path) -> str | None:
    try:
        return path.read_text(encoding="ascii").strip()
    except (OSError, UnicodeDecodeError):
        return None


def _cgroup_bytes(text: str, path: Path) -> int:
    if not text.isdigit():
        raise Ladybug4jError(
            "LBJ-python-invalid-argument", f"the memory limit {text!r} in {path} is not a byte count"
        )
    return int(text)


@dataclass(frozen=True)
class PublishedLimits:
    """The client limits the jar publishes for launchers."""

    min_memory_budget_bytes: int
    default_memory_percent_of_physical: int


def published_limits(jar: Path) -> PublishedLimits:
    """The jar's client-limits resource, read without a JVM."""
    with zipfile.ZipFile(jar) as archive:
        text = archive.read(CLIENT_LIMITS_RESOURCE).decode("utf-8")
    values = {}
    for line in text.splitlines():
        key, sep, value = line.partition("=")
        if sep:
            values[key.strip()] = int(value.strip())
    return PublishedLimits(values["min-memory-budget-bytes"], values["default-memory-percent-of-physical"])
