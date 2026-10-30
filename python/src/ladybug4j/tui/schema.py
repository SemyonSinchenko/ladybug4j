"""The schema browser: node and relationship tables with their properties, from the catalog."""

from __future__ import annotations

import re
from dataclasses import dataclass

from rich.text import Text
from textual.widgets import Tree

from . import keys

NODE_GROUP = "Node tables"
REL_GROUP = "Relationship tables"
# A simple catalog type reads `LOGICAL(PHYSICAL)`; the browser shows the logical name.
_SIMPLE_TYPE = re.compile(r"([A-Z][A-Z0-9_]*)\([A-Z][A-Z0-9_]*\)")


@dataclass(frozen=True)
class TableGroup:
    name: str
    kind: str
    properties: list[dict]


def groups(rows: list[dict]) -> tuple[list[TableGroup], list[TableGroup]]:
    """The node tables and the relationship tables of catalog ``rows``, each in catalog order,
    with its property rows in catalog order."""
    tables: dict[tuple[str, str], TableGroup] = {}
    for row in rows:
        key = (row["kind"], row["table"])
        if key not in tables:
            tables[key] = TableGroup(row["table"], row["kind"], [])
        tables[key].properties.append(row)
    nodes = [table for table in tables.values() if table.kind == "NODE"]
    relationships = [table for table in tables.values() if table.kind == "REL"]
    return nodes, relationships


def type_text(catalog_type: str) -> str:
    match = _SIMPLE_TYPE.fullmatch(catalog_type)
    return match.group(1) if match else catalog_type


def property_label(row: dict) -> Text:
    """``firstName  STRING``, then ``key`` for the primary key, the index mode, and
    ``unsupported`` (in the warning color) for values queries cannot read."""
    label = Text(row["property"])
    label.append("  " + type_text(row["type"]), "dim")
    if row["primary_key"]:
        label.append("  key", "bold")
    if row["index_mode"]:
        label.append("  " + row["index_mode"], "italic")
    if row["support"] != "SUPPORTED":
        label.append("  unsupported", "yellow")
    return label


class SchemaTree(Tree):
    """Groups expanded, tables collapsed; selecting a table or property inserts its name.

    Node data is the name to insert, or ``None`` for group and message nodes."""

    BINDINGS = keys.bindings(keys.SCHEMA)

    def __init__(self, **kwargs) -> None:
        super().__init__("Schema", **kwargs)
        self.show_root = False
        self.auto_expand = False

    def show_catalog(self, rows: list[dict]) -> None:
        self.clear()
        nodes, relationships = groups(rows)
        for title, tables in ((NODE_GROUP, nodes), (REL_GROUP, relationships)):
            group = self.root.add(title, data=None, expand=True)
            for table in tables:
                node = group.add(Text(table.name, "bold"), data=table.name)
                for row in table.properties:
                    node.add_leaf(property_label(row), data=row["property"])
        self.root.expand()

    def show_message(self, text: str) -> None:
        self.clear()
        self.root.add_leaf(Text(text), data=None)
        self.root.expand()
