"""An open read-only Ladybug database."""

from __future__ import annotations

import os
import threading
import weakref

import pyarrow as pa

from . import _bridge, _jvm, _stream
from ._memory import parse_size
from .errors import Ladybug4jError


CODEGEN_MODES = ("interpreted", "adaptive")


class Database:
    """A Ladybug database file opened read-only.

    ``threads`` is the worker count of its queries, a positive int; by default the engine's,
    the number of available processors. ``codegen`` is how query parts run:
    ``"adaptive"`` (the default) compiles a part in the background once it has run long enough,
    and then uses the compiled or the uncompiled form, whichever measures faster, while the query
    runs; ``"interpreted"`` never compiles.
    ``optimizer_rules`` is a list of optional optimizations to switch on by name, and
    ``disabled_optimizer_rules`` a list to switch off. ``AggregateOptionalMatches``,
    ``WeightedRecursiveWalks``,
    ``TopKBoundaryFlatten``, ``DegreeMomentEstimates``, ``ClosureSampleEstimates``,
    ``NegatedEdgeDensity``, ``MaskedCorrelatedDomains``, ``MaskedClosingBuilds``,
    ``MergePassThroughMatches``, ``UnrollShortWalks``, ``CorrelatedKeyMasks`` and ``MultiTableRelCounts`` are on by default; the others are off. ``["TimeRespectingOrderedSteps"]`` makes searches for paths whose relationship
    times increase skip relationships that cannot continue a path, which pays on graphs where
    some nodes have many relationships. ``["GeneratedTopK"]`` compiles the sorting step of
    ``ORDER BY ... LIMIT`` queries when ``codegen`` compiles; it is not faster yet.
    ``["AggregateKeysByNodeId"]`` makes queries that count or sum per text property of a node,
    such as ``RETURN t.name, count(*)``, group by the node first and read the text once per
    node; it pays when many rows share a node. ``AggregateOptionalMatches`` (on by default) makes queries
    that count or sum what an ``OPTIONAL MATCH`` finds per row, such as
    ``OPTIONAL MATCH (p)-[:knows]-()<-[:hasCreator]-(m) WITH p, count(m)``, count the matches
    of each row before joining them to the rows instead of listing every match; it pays when
    rows have many matches. ``["CountExtendTrees"]`` answers ``count(*)``
    over a pattern where three or more relationships meet at one node, such as a message with
    its tags, likes and replies, by counting relationships per node instead of listing every
    combination. ``["AdaptiveConjunctOrder"]`` checks the conditions of a ``WHERE`` clause that
    compare values of two different relationships or nodes in the order that drops rows
    fastest, as observed while the query runs; it pays when a narrow condition, such as a short
    time window, would otherwise be checked last. ``["BatchFlatMatches"]`` passes on the many
    matches of one row in a join together instead of one at a time, which pays when a row
    matches many others, such as a person with many comments. ``["DistinctRecursiveWalks"]``
    lets a pattern such as ``-[:knows*1..2]-`` return each reached node once per length instead
    of once per route, when the query only counts distinct values or returns ``DISTINCT`` rows;
    it pays when many routes lead to the same node, such as friends of friends.
    ``["WeightedRecursiveWalks"]`` lets such a pattern return each reached node once per length
    together with its number of routes, which counts, sums and sorts use as that many rows; it
    pays when many routes lead to the same node and the query counts rows or sorts with a
    ``LIMIT``, such as the most recent posts of friends of friends.
    ``["DegreeCounts"]`` counts the relationships of each node from stored list sizes instead of
    reading every related node, when the query only counts or groups by the first node, such as
    ``MATCH (p:Person)<-[:hasCreator]-(c) RETURN p.name, count(*)``, or counts distinct values of
    the first node, such as ``RETURN count(DISTINCT p.name)``.
    ``["TopKBoundaryFlatten"]`` skips rows that cannot reach a top-k result before joins repeat
    them, such as the newest comments of friends ordered by date with ``LIMIT``.
    ``["SpreadFanOut"]`` shares the work of a query that starts from one node looked up by its
    key and fans out over several relationships, such as the comments of one person's friends,
    among all threads instead of one.
    ``["BatchAndByteJoinCost"]`` chooses the order of joins by an estimate of the work each
    step does instead of the number of rows it produces; it is experimental and makes some
    queries faster and others slower.
    ``["SemiMaskedJoinCost"]`` chooses the order of joins knowing that a selective side of a
    join can skip most rows of the other side; it is experimental.
    ``["NotNullAndInequalityShares"]`` chooses the order of joins assuming that ``IS NOT NULL``
    and ``<>`` keep most rows; it is experimental.
    ``["SeedDegreeEstimates"]`` chooses the order of joins assuming that a query starting from
    one node, such as one looked up by its key, finds more neighbours than an average node has;
    it is experimental.
    ``DegreeMomentEstimates`` (on by default) chooses the order of joins knowing that a node
    reached by following a relationship, such as a friend, tends to have more relationships of
    every kind than an average node; it reads extra statistics once per database, which takes
    about a second on a large one.
    ``ClosureSampleEstimates`` (on by default) chooses the order of joins knowing how often a
    pattern that closes a loop, such as a reply to a post by a friend, really closes; it samples
    each loop once per database, which takes up to a few tenths of a second.
    ``NegatedEdgeDensity`` (on by default) chooses the order of joins knowing that a condition
    such as ``NOT (a)-[:KNOWS]->(b)`` usually keeps almost every row.
    If a query gets slower with them, switch them off with
    ``disabled_optimizer_rules=["DegreeMomentEstimates", "ClosureSampleEstimates",
    "NegatedEdgeDensity"]``.
    ``["EmptyListCosts"]`` also puts first the steps of a pattern that most often find nothing,
    such as the likes of a message, so fewer rows reach the later steps; it is experimental.
    ``["CanonicalJoinOrderTies"]`` makes a query whose patterns are written in a different order
    get the same join order when several orders are estimated to cost the same; it is
    experimental.
    ``["GreedyJoinOrderBound"]`` prepares queries that match large patterns faster by first
    finding a good join order quickly and then skipping every order that would cost more; it
    normally picks the same order, and on some patterns it makes preparing a little slower; it
    is experimental.
    ``["UncappedCorrelatedDomains"]`` changes the order in which a ``MATCH`` that continues from
    earlier clauses reads its nodes: it starts from the nodes its own filters keep few. It makes
    many such queries faster and some slower; it is experimental.
    ``MaskedCorrelatedDomains`` (on by default) does the same only for a ``MATCH`` whose nodes
    the earlier clauses will not narrow down for it, and keeps the usual order where they will.
    If such a query gets slower, switch it off with
    ``disabled_optimizer_rules=["MaskedCorrelatedDomains"]``.
    ``MaskedClosingBuilds`` (on by default) helps patterns that close a cycle, such as two people
    who are both members of the same forum: when one side of the pattern keeps few rows, the
    query starts there and checks the closing relationship only for the nodes it reached.
    If such a query gets slower, switch it off with
    ``disabled_optimizer_rules=["MaskedClosingBuilds"]``.
    ``MergePassThroughMatches`` (on by default) plans ``MATCH (a)-[:knows]->(b) WITH *
    MATCH (b)-[:knows]->(c)`` like ``MATCH (a)-[:knows]->(b), (b)-[:knows]->(c)``, so the way a
    query is split into ``MATCH`` clauses does not change how fast it runs.
    ``UnrollShortWalks`` (on by default) runs a path of a fixed length from 1 to 4, such as
    ``-[:Transfer*2..2]->``, as that many single steps when the query does not read the path
    itself; such counts get much faster. ``CorrelatedKeyMasks`` (on by default) makes an
    ``OPTIONAL MATCH`` that continues from earlier rows read only the nodes those rows reached.
    ``MultiTableRelCounts`` (on by default) answers ``count(*)`` over one relationship of any
    type, such as ``MATCH (a)-[r]->(b) RETURN count(*)``, from stored counts instead of reading
    every relationship.
    ``["ToOneExtensions"]`` makes steps to a node's only neighbour, such as a message's creator,
    run without splitting the rows; it makes such queries much faster and a few very short
    queries slightly slower. ``["ToOneExtensionCosts"]``, used with it, also lets the query start
    from the other end of such a step; it pays on some queries and makes others several times
    slower, so it is experimental.
    ``work_dir`` is a directory for temporary files that queries may write when they need
    more memory than allowed; it is created if missing. Without it such a query fails.
    ``max_spill`` limits the disk space of the temporary files, as bytes or a size such as
    ``"4G"``, and needs ``work_dir``. Invalid values raise ``LBJ-python-invalid-argument`` before
    anything opens. The database's memory budget is the data budget of the process
    memory limit (see :func:`ladybug4j.start`), and all databases of the process share it:
    together they never use more. ``memory_status`` shows how much of it is in use.

    Opening starts the process's JVM with the default configuration if :func:`ladybug4j.start`
    was not called first. Closing closes the database's connections and results; tables
    already read from it stay valid. ``close`` is idempotent, and the database is a context
    manager whose exit closes it.
    """

    def __init__(
        self,
        path: str | os.PathLike[str],
        *,
        threads: int | None = None,
        codegen: str | None = None,
        optimizer_rules: list[str] | None = None,
        disabled_optimizer_rules: list[str] | None = None,
        work_dir: str | os.PathLike[str] | None = None,
        max_spill: int | str | None = None,
    ) -> None:
        if threads is not None and (isinstance(threads, bool) or not isinstance(threads, int) or threads < 1):
            raise Ladybug4jError(
                "LBJ-python-invalid-argument", f"threads must be None or a positive int, got {threads!r}"
            )
        if codegen is not None and codegen not in CODEGEN_MODES:
            raise Ladybug4jError(
                "LBJ-python-invalid-argument",
                f"codegen {codegen!r} is not one of {', '.join(CODEGEN_MODES)}",
            )
        rules = _rule_names(optimizer_rules, "optimizer_rules")
        disabled = _rule_names(disabled_optimizer_rules, "disabled_optimizer_rules")
        for name in rules:
            if name in disabled:
                raise Ladybug4jError(
                    "LBJ-python-invalid-argument",
                    f"optimizer rule {name!r} is both in optimizer_rules and disabled_optimizer_rules",
                )
        work_path, spill_quota = _work_options(work_dir, max_spill)
        self._path = os.fspath(path)
        self._lock = threading.Lock()
        self._connections: weakref.WeakSet[object] = weakref.WeakSet()
        _jvm.ensure_started()
        known = _bridge.opt_in_optimizer_rules()
        for name in rules + disabled:
            if name not in known:
                raise Ladybug4jError(
                    "LBJ-python-invalid-argument",
                    f"optimizer rule {name!r} is not one of {', '.join(known)}",
                )
        self._session = _bridge.open_session(
            os.path.abspath(self._path),
            _jvm.data_budget(),
            0 if threads is None else threads,
            codegen.upper() if codegen is not None else _bridge.default_codegen_mode(),
            rules,
            disabled,
            work_path,
            spill_quota,
        )
        _jvm.register_database(self)
        # Closes the Java session if the database is dropped without close.
        self._finalizer = weakref.finalize(self, _close_session, self._session)

    @property
    def path(self) -> str:
        return self._path

    def _require_open(self) -> _bridge.Session:
        session = self._session
        if session is None:
            raise Ladybug4jError("LBJ-python-database-closed", f"the database {self._path} is closed")
        return session

    def _add_connection(self, connection: object) -> _bridge.Session:
        with self._lock:
            session = self._require_open()
            self._connections.add(connection)
            return session

    def memory_status(self) -> pa.Table:
        """The database's memory use as a table with the columns ``section``, ``name``,
        ``pool``, ``metric``, and ``value``.

        ``BUDGET`` rows describe the whole budget (``budget_bytes``, ``total_bytes``) and, named
        ``shared``, the memory all databases of the process share, ``POOL``
        rows each memory pool, such as ``CLIENT_RESULTS`` for results not yet released,
        ``HOLDER`` rows what holds memory in a pool, ``SPILL`` rows the temporary files of
        queries that needed more memory than allowed (named ``off`` without ``work_dir``),
        and ``QUERY`` rows the memory of each running query. The table stays valid after the database
        is closed. Raises ``LBJ-python-database-closed`` on a closed database.
        """
        session = self._require_open()
        return _stream.import_filled(lambda address: _bridge.memory_status(session, address)).read_all()

    def catalog(self) -> pa.Table:
        """The database's schema as a table with one row per property of every node and
        relationship table.

        The columns are ``table``, ``kind`` (``NODE`` or ``REL``), ``property``, ``type``,
        ``support`` (``SUPPORTED`` or ``UNSUPPORTED``, whether queries can read the property's
        values), ``primary_key``, and ``index_mode``: how an index on the property is used
        (``NATIVE``, ``REBUILT``, or ``SCAN``), or null without one. The table stays valid
        after the database is closed. Raises ``LBJ-python-database-closed`` on a closed
        database.
        """
        session = self._require_open()
        return _stream.import_filled(lambda address: _bridge.catalog(session, address)).read_all()

    def completions(self, text: str, cursor: int) -> pa.Table:
        """Completion candidates for the word that ends at ``cursor`` in the query ``text``.

        ``cursor`` is a ``str`` index into ``text``, from ``0`` to ``len(text)``. The table has
        the columns ``candidate``, ``kind`` (``KEYWORD``, ``LABEL``, ``REL_TYPE``, or
        ``PROPERTY``), and ``replace_start``, where the word starts, so
        ``text[replace_start:cursor]`` is the part a candidate replaces. Incomplete or
        malformed text never raises; it may give no candidates. Example::

            database.completions("MATCH (n:Per", 12)  # Person, LABEL, 9

        A ``text`` that is not a ``str`` or a ``cursor`` outside the text raises
        ``LBJ-python-invalid-argument``; a closed database raises
        ``LBJ-python-database-closed``.
        """
        if not isinstance(text, str):
            raise Ladybug4jError("LBJ-python-invalid-argument", f"text must be a str, got {type(text).__name__}")
        if isinstance(cursor, bool) or not isinstance(cursor, int) or not 0 <= cursor <= len(text):
            raise Ladybug4jError(
                "LBJ-python-invalid-argument",
                f"cursor must be an int from 0 to {len(text)}, the length of the text, got {cursor!r}",
            )
        session = self._require_open()
        # A str index counts code points, as the Java cursor does.
        return _stream.import_filled(lambda address: _bridge.completions(session, text, cursor, address)).read_all()

    def close(self) -> None:
        """Closes every connection and result of the database, then the database."""
        with self._lock:
            if self._session is None:
                return
            connections = list(self._connections)
            self._session = None
        try:
            for connection in connections:
                connection.close()
        finally:
            _jvm.unregister_database(self)
            self._finalizer()

    def __enter__(self) -> Database:
        return self

    def __exit__(self, *exc_info: object) -> None:
        self.close()

    def __repr__(self) -> str:
        state = "closed" if self._session is None else "open"
        return f"Database({self._path!r}, {state})"


def _work_options(
    work_dir: str | os.PathLike[str] | None, max_spill: int | str | None
) -> tuple[str, int]:
    """The absolute work directory (empty for none) and the spill quota in bytes (0 for none)."""
    if max_spill is not None and work_dir is None:
        raise Ladybug4jError(
            "LBJ-python-invalid-argument",
            "max_spill needs work_dir: it limits the temporary files written there",
        )
    if work_dir is None:
        return "", 0
    try:
        path = os.path.abspath(os.fspath(work_dir))
    except TypeError:
        raise Ladybug4jError(
            "LBJ-python-invalid-argument", f"work_dir must be a path, got {work_dir!r}"
        ) from None
    if os.path.exists(path) and not os.path.isdir(path):
        raise Ladybug4jError(
            "LBJ-python-invalid-argument", f"work_dir {path} exists and is not a directory"
        )
    if max_spill is None:
        return path, 0
    if isinstance(max_spill, bool) or not isinstance(max_spill, (int, str)):
        raise Ladybug4jError(
            "LBJ-python-invalid-argument", f"max_spill must be bytes or a size, got {max_spill!r}"
        )
    if isinstance(max_spill, int):
        if max_spill < 0:
            raise Ladybug4jError(
                "LBJ-python-invalid-argument", f"max_spill must not be negative, got {max_spill}"
            )
        return path, max_spill
    return path, parse_size(max_spill, "max_spill")


def _rule_names(names: object, option: str) -> list[str]:
    if names is None:
        return []
    if not isinstance(names, (list, tuple)) or not all(isinstance(name, str) for name in names):
        raise Ladybug4jError(
            "LBJ-python-invalid-argument",
            f"{option} must be None or a list of rule names, got {names!r}",
        )
    if len(set(names)) != len(names):
        raise Ladybug4jError("LBJ-python-invalid-argument", f"{option} names a rule twice: {names!r}")
    return list(names)


def _close_session(session: _bridge.Session) -> None:
    try:
        _bridge.close(session)
    except Ladybug4jError as failure:
        # Also runs from garbage collection, where an exception would only reach standard error.
        _jvm.logger.warning("closing a database session failed: %s", failure)
