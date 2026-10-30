"""Process memory sizing without a JVM: sizes, the split, physical memory, and published limits."""

from __future__ import annotations

from pathlib import Path

import pytest

import ladybug4j
from ladybug4j import _java_home, _memory

MIB = 1 << 20
GIB = 1 << 30


@pytest.mark.parametrize(
    ("text", "expected"),
    [
        ("4GiB", 4 * GIB),
        ("4g", 4 * GIB),
        ("4G", 4 * GIB),
        ("4gib", 4 * GIB),
        ("4294967296", 4 * GIB),
        ("0", 0),
        ("1k", 1024),
        ("1KiB", 1024),
        ("512M", 512 * MIB),
        ("512mib", 512 * MIB),
        ("2T", 2 << 40),
        ("2TiB", 2 << 40),
        ("8388607T", (8388607 << 40)),
        ("9223372036854775807", (1 << 63) - 1),
    ],
)
def test_valid_sizes(text, expected):
    assert _memory.parse_size(text, "--max-memory") == expected


@pytest.mark.parametrize(
    "text", ["4.5G", "-1G", "4GB", "4 G", " 4G", "G", "", "4KB", "4Gi", "0x10", "1e9", "４G"]
)
def test_malformed_sizes(text):
    with pytest.raises(ladybug4j.Ladybug4jError) as raised:
        _memory.parse_size(text, "--max-memory")
    assert raised.value.code == "LBJ-python-invalid-argument"
    assert "--max-memory" in raised.value.message
    assert _memory.SIZE_FORMS in raised.value.message


@pytest.mark.parametrize("text", ["99999999999T", "8388608T", "9223372036854775808", "8589934592G"])
def test_sizes_that_overflow_int64(text):
    with pytest.raises(ladybug4j.Ladybug4jError) as raised:
        _memory.parse_size(text, "--max-spill")
    assert raised.value.code == "LBJ-python-invalid-argument"
    assert "--max-spill" in raised.value.message and "64-bit" in raised.value.message


@pytest.mark.parametrize(
    ("limit", "heap", "data_budget"),
    [
        (448 * MIB, 256 * MIB, 64 * MIB),
        (512 * MIB, 256 * MIB, 128 * MIB),
        (4 * GIB, 1 * GIB, 3_087_007_744),
        (64 * GIB, 8 * GIB, 56 * GIB - 128 * MIB),
        (100 * GIB, 8 * GIB, 92 * GIB - 128 * MIB),
        # A quarter that is not a whole number of MiB is rounded down.
        (4 * GIB + 3 * MIB, 1 * GIB, 3 * GIB + 3 * MIB - 128 * MIB),
    ],
)
def test_split(limit, heap, data_budget):
    parts = _memory.split(limit)
    assert (parts.heap, parts.overhead, parts.data_budget) == (heap, 128 * MIB, data_budget)
    assert parts.heap + parts.overhead + parts.data_budget == limit


def test_the_smallest_limit_leaves_exactly_the_minimum_budget():
    assert _memory.smallest_limit(64 * MIB) == 448 * MIB
    assert _memory.check_limit(448 * MIB, 1 << 40, 64 * MIB).data_budget == 64 * MIB
    with pytest.raises(ladybug4j.Ladybug4jError) as raised:
        _memory.check_limit(448 * MIB - 1, 1 << 40, 64 * MIB)
    assert raised.value.code == "LBJ-python-invalid-argument"
    assert f"{448 * MIB} bytes (448 MiB)" in raised.value.message


def test_a_limit_above_physical_memory_states_both_numbers():
    with pytest.raises(ladybug4j.Ladybug4jError) as raised:
        _memory.check_limit(8 * GIB + 1, 8 * GIB, 64 * MIB)
    assert raised.value.code == "LBJ-python-invalid-argument"
    assert str(8 * GIB + 1) in raised.value.message and str(8 * GIB) in raised.value.message
    assert _memory.check_limit(8 * GIB, 8 * GIB, 64 * MIB).limit == 8 * GIB


def test_the_default_limit_is_eighty_percent_rounded_down():
    assert _memory.default_limit(10 * GIB) == 8 * GIB
    assert _memory.default_limit(101) == 80


def fake_sysconf(pages: int, page_size: int = 4096):
    return lambda name: {"SC_PHYS_PAGES": pages, "SC_PAGE_SIZE": page_size}[name]


def cgroup_root(tmp_path: Path, v2: str | None = None, v1: str | None = None) -> Path:
    if v2 is not None:
        (tmp_path / "sys/fs/cgroup").mkdir(parents=True, exist_ok=True)
        (tmp_path / "sys/fs/cgroup/memory.max").write_text(v2 + "\n")
    if v1 is not None:
        (tmp_path / "sys/fs/cgroup/memory").mkdir(parents=True, exist_ok=True)
        (tmp_path / "sys/fs/cgroup/memory/memory.limit_in_bytes").write_text(v1 + "\n")
    return tmp_path


MACHINE = 16 * GIB


@pytest.mark.parametrize(
    ("v2", "v1", "expected"),
    [
        (None, None, MACHINE),
        ("max", None, MACHINE),
        (str(2 * GIB), None, 2 * GIB),
        (str(32 * GIB), None, MACHINE),
        (None, "9223372036854771712", MACHINE),
        (None, str(3 * GIB), 3 * GIB),
        ("max", str(3 * GIB), 3 * GIB),
        (str(1 * GIB), str(3 * GIB), 1 * GIB),
    ],
)
def test_physical_memory_is_the_smallest_set_limit(tmp_path, v2, v1, expected):
    root = cgroup_root(tmp_path, v2, v1)
    assert _memory.physical_memory(root, fake_sysconf(MACHINE // 4096)) == expected


def test_the_real_physical_memory_is_positive():
    assert _memory.physical_memory() > 0


def test_the_published_limits_match_the_package_and_the_contract():
    limits = _memory.published_limits(_java_home.vendored_jar())
    assert limits.min_memory_budget_bytes == 64 * MIB
    assert limits.default_memory_percent_of_physical == _memory.DEFAULT_PERCENT_OF_PHYSICAL == 80
