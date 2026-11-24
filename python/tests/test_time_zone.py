"""The connection's session time zone and the temporal functions that read it."""

from __future__ import annotations

import pytest

import ladybug4j
from conftest import BULK_DB

INSTANT = "CAST('2024-07-01 12:00:00+00' AS TIMESTAMP_TZ)"


@pytest.fixture
def connection(jvm):
    with ladybug4j.Database(BULK_DB) as database, ladybug4j.Connection(database) as conn:
        yield conn


def value(connection, expression):
    with connection.execute(f"RETURN {expression} AS v") as result:
        return result.get_as_arrow().column("v")[0].as_py()


def test_default_zone_is_utc(connection):
    assert connection.time_zone == "UTC"
    assert value(connection, "current_timezone()") == "UTC"
    assert value(connection, f"hour({INSTANT})") == 12


def test_setting_the_zone_changes_later_queries(connection):
    connection.time_zone = "America/New_York"
    assert connection.time_zone == "America/New_York"
    assert value(connection, "current_timezone()") == "America/New_York"
    assert value(connection, f"hour({INSTANT})") == 8
    assert value(connection, "hour(timestamp('2024-07-01 12:00:00'))") == 12


def test_offset_zone(connection):
    connection.time_zone = "+05:30"
    assert value(connection, f"minute({INSTANT})") == 30


def test_invalid_zone_keeps_the_current_one(connection):
    connection.time_zone = "Asia/Kolkata"
    with pytest.raises(ladybug4j.Ladybug4jError):
        connection.time_zone = "Nope/Zone"
    assert connection.time_zone == "Asia/Kolkata"


def test_non_string_zone_is_rejected(connection):
    with pytest.raises(ladybug4j.Ladybug4jError):
        connection.time_zone = 5


def test_each_connection_has_its_own_zone(jvm):
    with ladybug4j.Database(BULK_DB) as database:
        with ladybug4j.Connection(database) as first, ladybug4j.Connection(database) as second:
            first.time_zone = "Asia/Tokyo"
            assert second.time_zone == "UTC"
