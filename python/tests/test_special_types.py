"""Change 158: BLOB, UUID and JSON results and parameters over the native fixture
special-types-db."""

from __future__ import annotations

import json
import uuid

import pyarrow as pa
import pytest

import ladybug4j
from conftest import REPOSITORY

DB = REPOSITORY / "fixtures/native-v49/node-scan/special-types-db/special-types-db"
EXPECTED = REPOSITORY / "fixtures/native-v49/node-scan/special-types-db/expected-values.json"


@pytest.fixture(scope="module")
def special(jvm):
    with ladybug4j.Database(DB) as database:
        yield database


@pytest.fixture(scope="module")
def rows():
    document = json.loads(EXPECTED.read_text(encoding="utf-8"))
    return document["tables"]["N"]["rows"]


def test_results_carry_native_arrow_types(special, rows):
    table = ladybug4j.Connection(special).execute(
        "MATCH (n:N) WHERE n.id < 20 RETURN n.id, n.u, n.b, n.j ORDER BY n.id"
    ).get_as_arrow()
    # pyarrow reads the arrow.uuid extension as its canonical UUID type over fixed_size_binary[16].
    uuid_type = table.schema.field("n.u").type
    assert getattr(uuid_type, "extension_name", None) == "arrow.uuid"
    assert uuid_type.storage_type == pa.binary(16)
    assert table.schema.field("n.b").type == pa.large_binary()
    assert table.schema.field("n.j").type == pa.large_string()
    for got, want in zip(table.to_pylist(), rows[:20]):
        u = got["n.u"]
        if isinstance(u, bytes):
            u = uuid.UUID(bytes=u)
        assert (None if u is None else str(u)) == want["u"]
        assert (None if got["n.b"] is None else got["n.b"].hex()) == want["b"]
        assert got["n.j"] == want["j"]


def test_uuid_and_bytes_parameters_select_their_row(special, rows):
    want = rows[10]
    table = ladybug4j.Connection(special).execute(
        "MATCH (n:N) WHERE n.u = $u AND n.b = $b RETURN n.id",
        {"u": uuid.UUID(want["u"]), "b": bytes.fromhex(want["b"])},
    ).get_as_arrow()
    assert table.column("n.id").to_pylist() == [10]


def test_blob_and_uuid_functions(special):
    table = ladybug4j.Connection(special).execute(
        "RETURN CAST(BLOB('\\\\xAA\\\\x00a') AS STRING) AS b, octet_length(BLOB('ab')) AS n,"
        " CAST(UUID('{A0EEBC99-9C0B-4EF8-BB6D-6BB9BD380A11}') AS STRING) AS u"
    ).get_as_arrow()
    assert table.to_pylist() == [
        {"b": "\\xAA\\x00a", "n": 2, "u": "a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11"}
    ]
