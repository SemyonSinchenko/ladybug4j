"""The errors the package raises.

Every failure is a :class:`Ladybug4jError` with a stable ``code``, a ``message``, and a
``span``: the ``(start, end)`` code-point offsets of the offending query text, or ``None``.
The subclass is chosen from the code alone through one explicit table; a code the table
does not list maps to the base class, so a misclassification can only pick a less specific
class and never loses the code.
"""

from __future__ import annotations


class Ladybug4jError(Exception):
    """Base class of every error the package raises."""

    def __init__(self, code: str, message: str, span: tuple[int, int] | None = None) -> None:
        super().__init__(code, message, span)
        self.code = code
        self.message = message
        self.span = span

    def __str__(self) -> str:
        return f"{self.code}: {self.message}"


class JvmError(Ladybug4jError):
    """The Java runtime could not be found, checked, started, or shut down."""


class QueryError(Ladybug4jError):
    """The query text does not parse or bind; ``span`` locates the offending text."""


class UnsupportedFeatureError(Ladybug4jError):
    """The query uses a feature Ladybug4j does not support yet; see ``support-matrix.json``."""


class QueryCancelledError(Ladybug4jError):
    """The query was cancelled, or did not stop in time after a cancellation."""


class DatabaseError(Ladybug4jError):
    """The database could not be opened, or changed while it was read."""


_EXACT: dict[str, type[Ladybug4jError]] = {
    "LBJ-python-java-home-unset": JvmError,
    "LBJ-python-java-home-invalid": JvmError,
    "LBJ-python-java-version": JvmError,
    "LBJ-python-vector-module-missing": JvmError,
    "LBJ-python-platform": JvmError,
    "LBJ-python-jar-missing": JvmError,
    "LBJ-python-jvm-already-started": JvmError,
    "LBJ-python-jvm-foreign": JvmError,
    "LBJ-python-jvm-start-failed": JvmError,
    "LBJ-python-jvm-shut-down": JvmError,
    "LBJ-python-shutdown-refused": JvmError,
    "LBJ-client-startup": JvmError,
    "LBJ-client-parser": QueryError,
    "LBJ-client-binder": QueryError,
    "LBJ-processor-execution-cancelled": QueryCancelledError,
    "LBJ-python-cancel-timeout": QueryCancelledError,
    "LBJ-client-open": DatabaseError,
    "LBJ-storage-database-changed": DatabaseError,
    # A plain package error; listed so the table names it explicitly.
    "LBJ-python-profile-unavailable": Ladybug4jError,
    # The placeholder diagnostics of support-matrix.json (status PLACEHOLDER). A test checks
    # this list against the committed matrix.
    "LBJ-binder-recursive-path": UnsupportedFeatureError,
    "LBJ-binder-unsupported-casts": UnsupportedFeatureError,
    "LBJ-binder-unsupported-expressions": UnsupportedFeatureError,
    "LBJ-binder-unsupported-literals": UnsupportedFeatureError,
    "LBJ-binder-unsupported-patterns": UnsupportedFeatureError,
    "LBJ-binder-unsupported-types": UnsupportedFeatureError,
    "LBJ-catalog-ddl": UnsupportedFeatureError,
    "LBJ-catalog-extension-types": UnsupportedFeatureError,
    "LBJ-catalog-transactions": UnsupportedFeatureError,
    "LBJ-common-nested-vectors": UnsupportedFeatureError,
    "LBJ-expression-case-else": UnsupportedFeatureError,
    "LBJ-expression-lambda-param": UnsupportedFeatureError,
    "LBJ-expression-list-lambda": UnsupportedFeatureError,
    "LBJ-expression-node-rel": UnsupportedFeatureError,
    "LBJ-expression-path": UnsupportedFeatureError,
    "LBJ-function-arbitrary-user-functions": UnsupportedFeatureError,
    "LBJ-function-extension-functions": UnsupportedFeatureError,
    "LBJ-function-table-functions": UnsupportedFeatureError,
    "LBJ-function-unsupported-builtin": UnsupportedFeatureError,
    "LBJ-function-unsupported-string-operations": UnsupportedFeatureError,
    "LBJ-graph-graph-entry": UnsupportedFeatureError,
    "LBJ-graph-path": UnsupportedFeatureError,
    "LBJ-main-arrow-export-type": UnsupportedFeatureError,
    "LBJ-main-client-parameters": UnsupportedFeatureError,
    "LBJ-main-ddl-execution": UnsupportedFeatureError,
    "LBJ-main-write-path": UnsupportedFeatureError,
    "LBJ-parser-unsupported-clauses": UnsupportedFeatureError,
    "LBJ-parser-unsupported-expressions": UnsupportedFeatureError,
    "LBJ-parser-unsupported-patterns": UnsupportedFeatureError,
    "LBJ-parser-unsupported-statements": UnsupportedFeatureError,
    "LBJ-planner-unsupported-plans": UnsupportedFeatureError,
    "LBJ-processor-accumulate-factorized": UnsupportedFeatureError,
    "LBJ-processor-aggregate": UnsupportedFeatureError,
    "LBJ-processor-count-rel-table": UnsupportedFeatureError,
    "LBJ-processor-cross-product": UnsupportedFeatureError,
    "LBJ-processor-distinct": UnsupportedFeatureError,
    "LBJ-processor-intersect": UnsupportedFeatureError,
    "LBJ-processor-order-by": UnsupportedFeatureError,
    "LBJ-processor-secondary-index-scan": UnsupportedFeatureError,
    "LBJ-storage-checkpoint-application": UnsupportedFeatureError,
    "LBJ-storage-csr-placeholders": UnsupportedFeatureError,
    "LBJ-storage-spilling": UnsupportedFeatureError,
    "LBJ-storage-wal": UnsupportedFeatureError,
    "LBJ-storage-wal-replay": UnsupportedFeatureError,
    "LBJ-storage-write-path": UnsupportedFeatureError,
    "LBJ-tools-shell": UnsupportedFeatureError,
    "LBJ-transaction-mvcc": UnsupportedFeatureError,
}

# Placeholder families whose members share a recorded prefix.
_PREFIXES: tuple[tuple[str, type[Ladybug4jError]], ...] = (
    ("LBJ-optimizer-pass-", UnsupportedFeatureError),
)


def error_class(code: str) -> type[Ladybug4jError]:
    """The error class of ``code``: its table entry, else the base class."""
    exact = _EXACT.get(code)
    if exact is not None:
        return exact
    for prefix, cls in _PREFIXES:
        if code.startswith(prefix):
            return cls
    return Ladybug4jError


def error_for(code: str, message: str, span: tuple[int, int] | None = None) -> Ladybug4jError:
    """The package error of ``code``, ``message``, and ``span``."""
    return error_class(code)(code, message, span)


__all__ = [
    "DatabaseError",
    "JvmError",
    "Ladybug4jError",
    "QueryCancelledError",
    "QueryError",
    "UnsupportedFeatureError",
    "error_class",
    "error_for",
]
