# Design

## Context

`CALL` failed in the parser (`IN_QUERY_CALL`, `STANDALONE_CALL_FUNCTION`), and the
function registry's table functions were a placeholder (`LBJ-function-table-functions`).
Native `v0.22.1` registers 25 table functions and 5 standalone table functions
(`src/function/function_collection.cpp`). Their output schemas, values and error texts
were observed with the released `liblbug` (`tools/generate-binder-fixtures.py`'s
oracle worker on in-memory schemas) and, for `show_tables` and `table_info`, are
already committed for the `bench-db` and `bench-schema-only-db` catalog fixtures.

The proposal depends on change 156, which is archived.

## Goals / Non-Goals

Goals: the in-query `CALL` clause with native binding rules, and every table function
whose rows follow from the decoded catalog or are fixed for a read-only engine.

Non-goals: write and DDL functions, standalone table functions (`clear_warnings`,
`project_graph`, `project_graph_cypher`, `drop_projected_graph`,
`local_cache_array_column`), file scans (`LOAD FROM` and the scan functions),
projected graphs (deferred change 201).

## Decisions

### D1. Functions

Implemented, with native column names and types:

| Function | Columns | Rows |
| --- | --- | --- |
| `show_tables()` | `id` UINT64, `name`, `type`, `database name`, `comment` | every node and rel table; type `NODE` or `REL`; database name `main(graph)` |
| `table_info(t)` | `property id` INT32, `name`, `type`, `default expression`, then `primary key` BOOL for a node table or `storage_direction` for a rel table | the table's properties; a rel table omits `_ID` |
| `show_connection(t)` | `source table name`, `destination table name`, `source table primary key`, `destination table primary key` | one row per rel table of the rel group |
| `show_sequences()` | `name`, `database name`, `start value`, `increment`, `min value`, `max value` INT64, `cycle` BOOL | every sequence |
| `show_macros()` | `name`, `definition` | every macro, `CREATE MACRO `NAME` (args) AS expr;` |
| `show_indexes()` | `table_name`, `index_name`, `index_type`, `property_names` STRING[], `extension_loaded` BOOL, `index_definition` | the primary-key hash index of every node table: `_PK`, `HASH`, the key, true, empty |
| `db_version()` | `version` | `0.22.1` |
| `storage_version()` | `version` UINT64 | 49 |
| `show_official_extensions()` | `name`, `description` | native's fixed list of 15 |
| `show_attached_databases()`, `show_warnings()`, `show_loaded_extensions()`, `show_projected_graphs()` | native columns | none: a read-only engine attaches nothing, copies nothing, loads no extension and projects no graph |

Every other table function fails with `LBJ-function-table-functions` naming it:
`current_setting` (native session settings this engine does not have), `show_functions`
(signatures of every native overload), `catalog_version` (an in-memory counter that is
not in the catalog file), `show_graphs`, `projected_graph_info`, and the storage
diagnostics `stats_info`, `storage_info`, `bm_info`, `file_info`, `disk_size_info`,
`disk_info`, `free_space_info`. A database whose catalog holds an index other than the
primary keys makes `show_indexes` fail the same way, because the extension index
definitions are not decoded.

`db_version` reports the native version this engine reads, not the Ladybug4j version:
queries written against native expect it.

### D2. Rows are bound, not executed

Every implemented function depends only on the catalog snapshot and its constant
arguments, so the binder computes its rows. The bound clause holds the output
variables and the rows as bound values; the plan reads them from a source operator. No
catalog object reaches execution.

### D3. Row order

Native fills these tables from hash maps (`show_tables` lists `replyOfPost` before
`Person`), so its order is an artifact. Rows here are in catalog ID order (table ID,
property ID, sequence and macro OID). A query that needs an order uses `ORDER BY`;
tests compare sorted rows with native.

### D4. Binding

- The function name is looked up case-insensitively. A scalar or aggregate function
  fails with `Binder exception: <name> is not a table or algorithm function.`; an
  unknown name with `Catalog exception: function <name> does not exist.`, as natively.
- Arguments must fold to constants. A `WITH`-projected literal is propagated by the
  projection rewrite and accepted, as natively. Any other expression fails with native's
  `Binder exception: <expression> has type <type> but LITERAL,PARAMETER,PATTERN was
  expected.`; a parameter, which native accepts, is unsupported because the rows are
  computed at binding. `table_info` and `show_connection` take a table name; an integer
  constant is rendered as its decimal text and null as the empty string, as native's
  implicit cast to `STRING` gives them (`table_info(1)` looks up a table named `1`).
- A wrong argument count fails with native's `Function <name> did not receive correct
  arguments:` message.
- Table lookups are case-insensitive. A missing table fails with `Catalog exception:
  <name> does not exist in catalog.`; `show_connection` over a node table fails with
  `Binder exception: Show connection can only be called on a rel table!`.
- `YIELD` must name every output column, each at most once, with an optional alias;
  otherwise binding fails with `Binder exception: Output variables must all appear in
  the yield clause.` Without `YIELD` the columns become variables under their native
  names. A name already in scope fails as `UNWIND`'s does.
- The `WHERE` of the clause filters its rows (the grammar puts it before `YIELD`).
- A clause after other reading clauses joins them by a cross product (change 154), as
  native's plan does.
- Diagnostics and the output variables carry the span of the function invocation, the
  definition site, as other variables carry theirs.
- `CALL f()` without a query stays the parser's `STANDALONE_CALL_FUNCTION`
  unsupported diagnostic, where native fails in its binder with `Only standalone table
  functions can be called without return statement.` for a table function; both refuse
  the statement, and the standalone functions are not implemented.

### D5. Catalog: table comments

The catalog decoder read each table's comment and dropped it. The node table and rel
group payloads now keep it, so `show_tables` returns `COMMENT ON TABLE` text.

### D6. Plan and operator

A new logical leaf `TableFunctionCall(columns, rows)` with an unflat schema of the
output variables (as `ExpressionsScan`), and a physical source of the same name
(`TABLE_FUNCTION_CALL(13)`, the code native's operator and the placeholder already
use): one worker, one morsel, writing the bound rows into owned vectors chunk by chunk.
Type renderings (`DECIMAL(5, 2)`, `INT64[]`, `STRUCT(a INT64, b STRING)`) come from the
decoded logical type.

## Risks / Trade-offs

- Row order differs from native without `ORDER BY` (D3).
- Parameter arguments are refused where native accepts them (D4).

## Gate record

`check` on AWS host B passed except `checkDatasetManifest`, which fails at HEAD as well.
The Python suite passed locally (838 passed, 1 skipped). The binder corpus holds 28
native-captured `call-*` entries.
