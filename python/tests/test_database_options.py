"""``Database`` engine options: the worker count, the code generation mode, the opt-in
optimizer rules, and the spill options."""

from __future__ import annotations

import pytest

import ladybug4j
from conftest import BENCHMARK_DB, BULK_DB, SESSION_MAX_MEMORY, memory_budget, profile
from ladybug4j import _bridge, _jvm, _memory

# Compilable filter regions on the benchmark fixture, as in CodegenModesTest.
FILTERS = "MATCH (c:Comment) WHERE c.content CONTAINS 'a' AND c.length > 100 RETURN c.ID, c.length"
# 131,080 rows in 64 morsels: enough work for every worker.
BULK_QUERY = "MATCH (b:bulk) WHERE b.id >= 0 RETURN b.id"


def generated_batches(rows: list[dict]) -> int:
    return sum(row["value"] for row in rows if row["metric"] == "generated_batches")


def workers(rows: list[dict]) -> int:
    return max(row["value"] for row in rows if row["metric"] == "workers")


def test_options_reach_the_engine(jvm):
    with ladybug4j.Database(BENCHMARK_DB, threads=2, codegen="interpreted") as database:
        assert memory_budget(database) == _memory.split(SESSION_MAX_MEMORY).data_budget
        rows = profile(database, FILTERS)
        assert generated_batches(rows) == 0
        assert workers(rows) <= 2
    with ladybug4j.Database(BENCHMARK_DB, codegen="adaptive") as database:
        report = ladybug4j.Connection(database).explain(FILTERS, codegen=True)
        assert report.startswith("CODEGEN mode=adaptive ")
    with ladybug4j.Database(BULK_DB, threads=2) as database:
        assert workers(profile(database, BULK_QUERY)) == 2
    with ladybug4j.Database(BULK_DB, threads=3) as database:
        assert workers(profile(database, BULK_QUERY)) == 3


def test_default_codegen_mode_is_adaptive(jvm):
    # Without the option the database follows the engine default, adaptive; a short query
    # finishes interpreted before any part has run long enough to compile.
    assert _bridge.default_codegen_mode() == "ADAPTIVE"
    with ladybug4j.Database(BENCHMARK_DB) as database:
        report = ladybug4j.Connection(database).explain(FILTERS, codegen=True)
        assert report.startswith("CODEGEN mode=adaptive ")
        assert generated_batches(profile(database, FILTERS)) == 0


@pytest.mark.parametrize("codegen", ["adaptive"])
def test_every_mode_runs_the_query(jvm, codegen):
    with ladybug4j.Database(BENCHMARK_DB, codegen=codegen) as database:
        compiled = ladybug4j.Connection(database).execute(FILTERS).get_as_arrow()
    with ladybug4j.Database(BENCHMARK_DB, codegen="interpreted") as database:
        scalar = ladybug4j.Connection(database).execute(FILTERS).get_as_arrow()
    assert compiled.sort_by("c.ID").equals(scalar.sort_by("c.ID"))


@pytest.mark.parametrize("threads", [0, -1, True, 1.5, "2"])
def test_invalid_threads_open_nothing(threads):
    opened = len(_jvm._open_databases)
    with pytest.raises(ladybug4j.Ladybug4jError) as raised:
        ladybug4j.Database(BENCHMARK_DB, threads=threads)
    assert raised.value.code == "LBJ-python-invalid-argument"
    assert "threads" in raised.value.message
    assert len(_jvm._open_databases) == opened


@pytest.mark.parametrize("codegen", ["fast", "EAGER", "eager", "tiered", "verify", "", 1])
def test_invalid_codegen_opens_nothing(codegen):
    opened = len(_jvm._open_databases)
    with pytest.raises(ladybug4j.Ladybug4jError) as raised:
        ladybug4j.Database(BENCHMARK_DB, codegen=codegen)
    assert raised.value.code == "LBJ-python-invalid-argument"
    assert "interpreted, adaptive" in raised.value.message
    assert len(_jvm._open_databases) == opened


# A time-respecting path search over the bulk fixture's timestamped ``knows`` relationships.
INCREASING = (
    "MATCH p = (a:person)-[:knows*2..2]->(b:person) WHERE all(i IN range(1, length(p) - 1)"
    " WHERE properties(rels(p), 'ts')[i + 1] > properties(rels(p), 'ts')[i]) RETURN count(*)"
)


def test_opt_in_optimizer_rules(jvm):
    assert _bridge.opt_in_optimizer_rules() == (
        "TimeRespectingOrderedSteps",
        "GeneratedTopK",
        "AggregateKeysByNodeId",
        "AggregateOptionalMatches",
        "CountExtendTrees",
        "AdaptiveConjunctOrder",
        "BatchFlatMatches",
        "DistinctRecursiveWalks",
        "WeightedRecursiveWalks",
        "DegreeCounts",
        "TopKBoundaryFlatten",
        "SpreadFanOut",
        "BatchAndByteJoinCost",
        "SemiMaskedJoinCost",
        "NotNullAndInequalityShares",
        "SeedDegreeEstimates",
        "DegreeMomentEstimates",
        "ClosureSampleEstimates",
        "NegatedEdgeDensity",
        "EmptyListCosts",
        "CanonicalJoinOrderTies",
        "GreedyJoinOrderBound",
        "UncappedCorrelatedDomains",
        "MaskedCorrelatedDomains",
        "MaskedClosingBuilds",
        "ToOneExtensions",
        "ToOneExtensionCosts",
        "MergePassThroughMatches",
        "UnrollShortWalks",
        "CorrelatedKeyMasks",
        "MultiTableRelCounts",
    )
    with ladybug4j.Database(BULK_DB, optimizer_rules=["TimeRespectingOrderedSteps"]) as database:
        connection = ladybug4j.Connection(database)
        assert " orderedSteps" in connection.explain(INCREASING)
        ordered = connection.execute(INCREASING).get_as_arrow()
    with ladybug4j.Database(BULK_DB) as database:
        connection = ladybug4j.Connection(database)
        assert "orderedSteps" not in connection.explain(INCREASING)
        assert connection.execute(INCREASING).get_as_arrow().equals(ordered)


# A walk counted per row: WeightedRecursiveWalks, on by default, marks its recursive extend.
WALK_COUNT = "MATCH (a:person)-[:knows*1..2]->(b:person) RETURN count(*)"


def test_default_optimizer_rules_switch_off_by_name(jvm):
    assert _bridge.default_optimizer_rules() == (
        "AggregateOptionalMatches",
        "WeightedRecursiveWalks",
        "TopKBoundaryFlatten",
        "DegreeMomentEstimates",
        "ClosureSampleEstimates",
        "NegatedEdgeDensity",
        "MaskedCorrelatedDomains",
        "MaskedClosingBuilds",
        "MergePassThroughMatches",
        "UnrollShortWalks",
        "CorrelatedKeyMasks",
        "MultiTableRelCounts",
    )
    with ladybug4j.Database(BULK_DB) as database:
        connection = ladybug4j.Connection(database)
        assert "weighted-walks" in connection.explain(WALK_COUNT)
        weighted = connection.execute(WALK_COUNT).get_as_arrow()
    with ladybug4j.Database(BULK_DB, disabled_optimizer_rules=["WeightedRecursiveWalks"]) as database:
        connection = ladybug4j.Connection(database)
        assert "weighted-walks" not in connection.explain(WALK_COUNT)
        assert connection.execute(WALK_COUNT).get_as_arrow().equals(weighted)


@pytest.mark.parametrize(
    "disabled",
    [["NoSuchRule"], "TopKBoundaryFlatten", ["TopKBoundaryFlatten"] * 2],
)
def test_invalid_disabled_optimizer_rules_open_nothing(jvm, disabled):
    opened = len(_jvm._open_databases)
    with pytest.raises(ladybug4j.Ladybug4jError) as raised:
        ladybug4j.Database(BENCHMARK_DB, disabled_optimizer_rules=disabled)
    assert raised.value.code == "LBJ-python-invalid-argument"
    assert "optimizer" in raised.value.message
    assert len(_jvm._open_databases) == opened


def test_a_rule_switched_on_and_off_opens_nothing(jvm):
    opened = len(_jvm._open_databases)
    with pytest.raises(ladybug4j.Ladybug4jError) as raised:
        ladybug4j.Database(
            BENCHMARK_DB,
            optimizer_rules=["TopKBoundaryFlatten"],
            disabled_optimizer_rules=["TopKBoundaryFlatten"],
        )
    assert raised.value.code == "LBJ-python-invalid-argument"
    assert "both" in raised.value.message
    assert len(_jvm._open_databases) == opened


@pytest.mark.parametrize(
    "rules",
    [["NoSuchRule"], "TimeRespectingOrderedSteps", [1], ["TimeRespectingOrderedSteps"] * 2],
)
def test_invalid_optimizer_rules_open_nothing(jvm, rules):
    opened = len(_jvm._open_databases)
    with pytest.raises(ladybug4j.Ladybug4jError) as raised:
        ladybug4j.Database(BENCHMARK_DB, optimizer_rules=rules)
    assert raised.value.code == "LBJ-python-invalid-argument"
    assert "optimizer" in raised.value.message
    if rules == ["NoSuchRule"]:
        assert "'NoSuchRule' is not one of TimeRespectingOrderedSteps" in raised.value.message
    assert len(_jvm._open_databases) == opened


def test_work_dir_options(jvm, tmp_path):
    work = tmp_path / "work"
    spill = work / "spill"
    with ladybug4j.Database(BENCHMARK_DB, work_dir=work, max_spill="1G") as database:
        rows = [row for row in database.memory_status().to_pylist() if row["section"] == "SPILL"]
        by_metric = {row["metric"]: row for row in rows}
        assert by_metric["quota_bytes"]["value"] == 1 << 30
        assert by_metric["quota_bytes"]["name"] == str(spill)
        assert by_metric["used_bytes"]["value"] == 0
    # Created when the database opened; its files are gone after close.
    assert spill.is_dir() and list(spill.iterdir()) == []
    with ladybug4j.Database(BENCHMARK_DB) as database:
        rows = [row for row in database.memory_status().to_pylist() if row["section"] == "SPILL"]
        assert {row["name"] for row in rows} == {"off"}


def test_invalid_work_dir_options_open_nothing(jvm, tmp_path):
    regular = tmp_path / "file"
    regular.write_text("x")
    opened = len(_jvm._open_databases)
    for options in ({"max_spill": "1G"}, {"work_dir": regular}, {"work_dir": tmp_path, "max_spill": -1}):
        with pytest.raises(ladybug4j.Ladybug4jError) as raised:
            ladybug4j.Database(BENCHMARK_DB, **options)
        assert raised.value.code == "LBJ-python-invalid-argument"
        assert "spill" in raised.value.message or "work_dir" in raised.value.message
    assert len(_jvm._open_databases) == opened
