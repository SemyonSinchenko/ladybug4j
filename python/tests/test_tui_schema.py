"""The schema browser: grouping catalog rows, labels, navigation, insertion, and toggling."""

from __future__ import annotations

import json

import pytest

import ladybug4j
from _pilot import editor, run_app, wait_until
from conftest import BENCHMARK_DB, REPOSITORY
from ladybug4j.tui.app import TuiApp
from ladybug4j.tui.schema import NODE_GROUP, REL_GROUP, SchemaTree, groups, property_label


def row(table, kind, prop, type_="STRING(STRING)", support="SUPPORTED", primary_key=False, index_mode=None):
    return {
        "table": table,
        "kind": kind,
        "property": prop,
        "type": type_,
        "support": support,
        "primary_key": primary_key,
        "index_mode": index_mode,
    }


ROWS = [
    row("knows", "REL", "since", "INT64(INT64)"),
    row("Person", "NODE", "ID", "INT64(INT64)", primary_key=True, index_mode="REBUILT"),
    row("Person", "NODE", "firstName"),
    row("Person", "NODE", "birthday", "DATE(INT32)", support="UNSUPPORTED"),
    row("workAt", "REL", "_ID", "INTERNAL_ID(INTERNAL_ID)", support="UNSUPPORTED"),
    row("Tag", "NODE", "ID", "INT64(INT64)", primary_key=True, index_mode="NATIVE"),
]


def test_groups_keep_the_catalog_order():
    nodes, relationships = groups(ROWS)
    assert [(table.name, [p["property"] for p in table.properties]) for table in nodes] == [
        ("Person", ["ID", "firstName", "birthday"]),
        ("Tag", ["ID"]),
    ]
    assert [table.name for table in relationships] == ["knows", "workAt"]
    assert groups([]) == ([], [])


@pytest.mark.parametrize(
    ("index", "label"),
    [
        (1, "ID  INT64  key  REBUILT"),
        (2, "firstName  STRING"),
        (3, "birthday  DATE  unsupported"),
        (4, "_ID  INTERNAL_ID  unsupported"),
        (5, "ID  INT64  key  NATIVE"),
    ],
)
def test_property_labels(index, label):
    assert property_label(ROWS[index]).plain == label


def test_a_complex_type_is_shown_as_the_catalog_gives_it():
    assert property_label(row("T", "NODE", "xs", "LIST(INT64)(LIST)")).plain == "xs  LIST(INT64)(LIST)"


@pytest.fixture
def app(jvm, tmp_path):
    return TuiApp(ladybug4j.Database(BENCHMARK_DB), state_dir=tmp_path)


def tree(app) -> SchemaTree:
    return app.query_one(SchemaTree)


def group_node(app, title):
    [node] = [node for node in tree(app).root.children if str(node.label) == title]
    return node


async def open_schema(app, pilot) -> None:
    await pilot.press("f2")
    await wait_until(pilot, lambda: len(tree(app).root.children) == 2, message="for the catalog")


async def move_to(pilot, tree_widget, node) -> None:
    for _ in range(200):
        if tree_widget.cursor_node is node:
            return
        await pilot.press("ctrl+n")
    raise AssertionError(f"did not reach {node.label}")


def test_navigate_to_a_property(app):
    async def scenario(app, pilot):
        await open_schema(app, pilot)
        assert app.focused is tree(app)
        [person] = [node for node in group_node(app, NODE_GROUP).children if node.data == "Person"]
        assert not person.is_expanded
        await move_to(pilot, tree(app), person)
        await pilot.press("space")
        assert person.is_expanded
        labels = {node.data: node.label.plain for node in person.children}
        catalog = [row for row in app._database.catalog().to_pylist() if row["table"] == "Person"]
        [key] = [row for row in catalog if row["primary_key"]]
        assert labels[key["property"]] == f"{key['property']}  INT64  key  {key['index_mode']}"
        assert labels["firstName"] == "firstName  STRING"
        assert set(labels) == {row["property"] for row in catalog}

    run_app(app, scenario)


def test_relationship_tables_are_in_their_own_group(app):
    relationships = set(json.loads((REPOSITORY / "fixtures/native-v49/optimizer/optimizer-fixture-manifest.json").read_text())["database"]["relationships"])

    async def scenario(app, pilot):
        await open_schema(app, pilot)
        assert {node.data for node in group_node(app, REL_GROUP).children} == relationships
        assert not {node.data for node in group_node(app, NODE_GROUP).children} & relationships

    run_app(app, scenario)


def test_selecting_a_property_inserts_its_name(app):
    async def scenario(app, pilot):
        editor(app).load_programmatically("MATCH (p:Person) RETURN p.")
        editor(app).move_cursor(editor(app).document.end)
        await open_schema(app, pilot)
        [person] = [node for node in group_node(app, NODE_GROUP).children if node.data == "Person"]
        person.expand()
        await pilot.pause()
        [first_name] = [node for node in person.children if node.data == "firstName"]
        await move_to(pilot, tree(app), first_name)
        await pilot.press("enter")
        assert editor(app).text == "MATCH (p:Person) RETURN p.firstName"
        assert app.focused is editor(app)
        assert tree(app).display

    run_app(app, scenario)


def test_the_schema_key_shows_and_hides_the_browser(app):
    async def scenario(app, pilot):
        await pilot.press("f2")
        assert tree(app).display and app.focused is tree(app)
        await pilot.press("f2")
        assert not tree(app).display and app.focused is editor(app)

    run_app(app, scenario)


def test_a_catalog_failure_is_the_only_node(jvm, tmp_path):
    database = ladybug4j.Database(BENCHMARK_DB)

    def failing():
        raise ladybug4j.Ladybug4jError("LBJ-client-internal", "no catalog")

    database.catalog = failing
    app = TuiApp(database, state_dir=tmp_path)

    async def scenario(app, pilot):
        await pilot.press("f2")
        await wait_until(pilot, lambda: len(tree(app).root.children) == 1)
        assert str(tree(app).root.children[0].label) == "LBJ-client-internal: no catalog"

    run_app(app, scenario)
