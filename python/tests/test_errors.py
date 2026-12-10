"""The error classes and the code table."""

from __future__ import annotations

import json

import pytest

from conftest import REPOSITORY
from ladybug4j import errors


@pytest.mark.parametrize(
    ("code", "cls"),
    [
        ("LBJ-client-parser", errors.QueryError),
        ("LBJ-client-binder", errors.QueryError),
        ("LBJ-planner-unsupported-plans", errors.UnsupportedFeatureError),
        ("LBJ-optimizer-pass-unwind-dedup-optimizer", errors.UnsupportedFeatureError),
        ("LBJ-main-client-parameter-types", errors.UnsupportedFeatureError),
        ("LBJ-python-parameter-range", errors.QueryError),
        ("LBJ-processor-execution-cancelled", errors.QueryCancelledError),
        ("LBJ-python-cancel-timeout", errors.QueryCancelledError),
        ("LBJ-client-open", errors.DatabaseError),
        ("LBJ-storage-database-changed", errors.DatabaseError),
        ("LBJ-python-java-home-unset", errors.JvmError),
        ("LBJ-python-jvm-already-started", errors.JvmError),
        ("LBJ-client-startup", errors.JvmError),
        ("LBJ-client-internal", errors.Ladybug4jError),
        ("LBJ-python-java-error", errors.Ladybug4jError),
        ("LBJ-python-result-consumed", errors.Ladybug4jError),
        ("LBJ-python-profile-unavailable", errors.Ladybug4jError),
        ("LBJ-never-heard-of-it", errors.Ladybug4jError),
    ],
)
def test_a_code_maps_to_its_class(code, cls):
    error = errors.error_for(code, "text")
    assert type(error) is cls
    assert isinstance(error, errors.Ladybug4jError)


def test_every_error_has_code_message_and_span():
    error = errors.error_for("LBJ-client-parser", "Parser exception: x", (3, 7))
    assert (error.code, error.message, error.span) == ("LBJ-client-parser", "Parser exception: x", (3, 7))
    assert str(error) == "LBJ-client-parser: Parser exception: x"
    plain = errors.error_for("LBJ-client-internal", "boom")
    assert plain.span is None
    assert str(plain) == "LBJ-client-internal: boom"


def test_every_placeholder_of_the_support_matrix_is_an_unsupported_feature():
    matrix = json.loads((REPOSITORY / "support-matrix.json").read_text())
    placeholders = [entry["diagnosticId"] for entry in matrix["contracts"] if entry["status"] == "PLACEHOLDER"]
    assert placeholders
    misclassified = [code for code in placeholders if errors.error_class(code) is not errors.UnsupportedFeatureError]
    assert misclassified == []
