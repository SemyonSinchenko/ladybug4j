"""ctypes layouts and helpers for the released Ladybug v0.22.1 `liblbug` C API.

Imported only inside the oracle worker functions of the fixture generators. Importing
ctypes opens the process handle (audit event `ctypes.dlopen`), which offline_check.py
rejects, so no `--check` path may import this module.
"""

from __future__ import annotations

import ctypes
import re


class Config(ctypes.Structure):
    # lbug_system_config from lbug.h at v0.22.1 (non-Apple layout).
    _fields_ = [
        ("buffer_pool_size", ctypes.c_uint64),
        ("max_num_threads", ctypes.c_uint64),
        ("enable_compression", ctypes.c_bool),
        ("read_only", ctypes.c_bool),
        ("max_db_size", ctypes.c_uint64),
        ("auto_checkpoint", ctypes.c_bool),
        ("checkpoint_threshold", ctypes.c_uint64),
        ("throw_on_wal_replay_failure", ctypes.c_bool),
        ("enable_checksums", ctypes.c_bool),
        ("enable_multi_writes", ctypes.c_bool),
        ("enable_default_hash_index", ctypes.c_bool),
        ("physical_plan_pool_per_thread", ctypes.c_uint64),
    ]


class Handle(ctypes.Structure):
    _fields_ = [("pointer", ctypes.c_void_p)]


class PreparedStatement(ctypes.Structure):
    _fields_ = [("statement", ctypes.c_void_p), ("bound_values", ctypes.c_void_p)]


class QueryResult(ctypes.Structure):
    _fields_ = [("result", ctypes.c_void_p), ("owned_by_cpp", ctypes.c_bool)]


class LogicalType(ctypes.Structure):
    _fields_ = [("data_type", ctypes.c_void_p)]


class FlatTuple(ctypes.Structure):
    _fields_ = [("flat_tuple", ctypes.c_void_p), ("owned_by_cpp", ctypes.c_bool)]


class Value(ctypes.Structure):
    _fields_ = [("value", ctypes.c_void_p), ("owned_by_cpp", ctypes.c_bool)]


class InternalId(ctypes.Structure):
    _fields_ = [("table_id", ctypes.c_uint64), ("offset", ctypes.c_uint64)]


class Date(ctypes.Structure):
    _fields_ = [("days", ctypes.c_int32)]


class Timestamp(ctypes.Structure):
    # Microseconds since the epoch.
    _fields_ = [("value", ctypes.c_int64)]


class Interval(ctypes.Structure):
    _fields_ = [("months", ctypes.c_int32), ("days", ctypes.c_int32), ("micros", ctypes.c_int64)]


class Int128(ctypes.Structure):
    _fields_ = [("low", ctypes.c_uint64), ("high", ctypes.c_int64)]


class ArrowSchema(ctypes.Structure):
    pass


class ArrowArray(ctypes.Structure):
    pass


# The Arrow C Data Interface array struct, as lbug.h declares it.
ArrowArray._fields_ = [
    ("length", ctypes.c_int64),
    ("null_count", ctypes.c_int64),
    ("offset", ctypes.c_int64),
    ("n_buffers", ctypes.c_int64),
    ("n_children", ctypes.c_int64),
    ("buffers", ctypes.POINTER(ctypes.c_void_p)),
    ("children", ctypes.POINTER(ctypes.POINTER(ArrowArray))),
    ("dictionary", ctypes.POINTER(ArrowArray)),
    ("release", ctypes.CFUNCTYPE(None, ctypes.POINTER(ArrowArray))),
    ("private_data", ctypes.c_void_p),
]


# The Arrow C Data Interface schema struct, as lbug.h declares it.
ArrowSchema._fields_ = [
    ("format", ctypes.c_char_p),
    ("name", ctypes.c_char_p),
    ("metadata", ctypes.c_char_p),
    ("flags", ctypes.c_int64),
    ("n_children", ctypes.c_int64),
    ("children", ctypes.POINTER(ctypes.POINTER(ArrowSchema))),
    ("dictionary", ctypes.POINTER(ArrowSchema)),
    ("release", ctypes.CFUNCTYPE(None, ctypes.POINTER(ArrowSchema))),
    ("private_data", ctypes.c_void_p),
]

# lbug_data_type_id values at v0.22.1, by the name Ladybug4j's LogicalTypeId uses.
DATA_TYPE_NAMES = {
    0: "ANY", 10: "NODE", 11: "REL", 12: "RECURSIVE_REL", 13: "SERIAL", 22: "BOOL", 23: "INT64",
    24: "INT32", 25: "INT16", 26: "INT8", 27: "UINT64", 28: "UINT32", 29: "UINT16", 30: "UINT8",
    31: "INT128", 43: "UINT128", 32: "DOUBLE", 33: "FLOAT", 34: "DATE", 35: "TIMESTAMP", 36: "TIMESTAMP_SEC",
    37: "TIMESTAMP_MS", 38: "TIMESTAMP_NS", 39: "TIMESTAMP_TZ", 40: "INTERVAL", 41: "DECIMAL",
    42: "INTERNAL_ID", 50: "STRING", 51: "BLOB", 52: "LIST", 53: "ARRAY", 54: "STRUCT", 55: "MAP",
    56: "UNION", 58: "POINTER", 59: "UUID",
}


# The exact-width integer binds of the C API (c_api/prepared_statement.cpp at v0.22.1), by the
# parameter type name a corpus entry uses. There is no SERIAL bind.
INTEGER_BIND_TYPES = {
    "INT64": ctypes.c_int64, "INT32": ctypes.c_int32, "INT16": ctypes.c_int16,
    "INT8": ctypes.c_int8, "UINT64": ctypes.c_uint64, "UINT32": ctypes.c_uint32,
    "UINT16": ctypes.c_uint16, "UINT8": ctypes.c_uint8,
}
# The exact-type floating binds and reads of the C API (c_api/prepared_statement.cpp and
# c_api/value.cpp at v0.22.1). A Python float passes through c_float or c_double unchanged
# except for FLOAT's narrowing, which the corpus checker rules out.
FLOATING_TYPES = {"FLOAT": ctypes.c_float, "DOUBLE": ctypes.c_double}
# A typed DECIMAL parameter or column type as a corpus entry writes it, such as `DECIMAL(5, 3)`.
DECIMAL_TYPE = re.compile(r"DECIMAL\((\d+), (\d+)\)")
# The timestamp binds and reads of the C API (lbug.h:636-683 and c_api/value.cpp at v0.22.1),
# by type name. Every lbug_timestamp*_t is one int64 count in the type's unit, so all of them
# pass as Timestamp; the reads check the value's exact type.
TIMESTAMP_SUFFIXES = {
    "TIMESTAMP": "", "TIMESTAMP_SEC": "_sec", "TIMESTAMP_MS": "_ms", "TIMESTAMP_NS": "_ns",
    "TIMESTAMP_TZ": "_tz",
}


def load(library_path: str):
    """Load the library and declare the return types of the calls the workers make."""
    lib = ctypes.CDLL(library_path)
    lib.lbug_default_system_config.restype = Config
    lib.lbug_get_version.restype = ctypes.c_void_p
    lib.lbug_prepared_statement_is_success.restype = ctypes.c_bool
    lib.lbug_prepared_statement_get_error_message.restype = ctypes.c_void_p
    lib.lbug_query_result_is_success.restype = ctypes.c_bool
    lib.lbug_query_result_get_error_message.restype = ctypes.c_void_p
    lib.lbug_query_result_get_num_columns.restype = ctypes.c_uint64
    lib.lbug_data_type_get_id.restype = ctypes.c_int
    lib.lbug_query_result_has_next.restype = ctypes.c_bool
    lib.lbug_value_is_null.restype = ctypes.c_bool
    lib.lbug_value_to_string.restype = ctypes.c_void_p
    lib.lbug_query_result_get_num_tuples.restype = ctypes.c_uint64
    lib.lbug_connection_set_max_num_thread_for_exec.argtypes = [ctypes.c_void_p, ctypes.c_uint64]
    statement = ctypes.POINTER(PreparedStatement)
    lib.lbug_prepared_statement_bind_bool.argtypes = [statement, ctypes.c_char_p, ctypes.c_bool]
    for type_name, c_type in INTEGER_BIND_TYPES.items():
        bind = getattr(lib, f"lbug_prepared_statement_bind_{type_name.lower()}")
        bind.argtypes = [statement, ctypes.c_char_p, c_type]
        bind.restype = ctypes.c_int
    for type_name, c_type in FLOATING_TYPES.items():
        bind = getattr(lib, f"lbug_prepared_statement_bind_{type_name.lower()}")
        bind.argtypes = [statement, ctypes.c_char_p, c_type]
        bind.restype = ctypes.c_int
        get = getattr(lib, f"lbug_value_get_{type_name.lower()}")
        get.argtypes = [ctypes.POINTER(Value), ctypes.POINTER(c_type)]
        get.restype = ctypes.c_int
    lib.lbug_prepared_statement_bind_date.argtypes = [statement, ctypes.c_char_p, Date]
    for suffix in TIMESTAMP_SUFFIXES.values():
        bind = getattr(lib, f"lbug_prepared_statement_bind_timestamp{suffix}")
        bind.argtypes = [statement, ctypes.c_char_p, Timestamp]
        bind.restype = ctypes.c_int
        get = getattr(lib, f"lbug_value_get_timestamp{suffix}")
        get.argtypes = [ctypes.POINTER(Value), ctypes.POINTER(Timestamp)]
        get.restype = ctypes.c_int
    lib.lbug_value_get_date.argtypes = [ctypes.POINTER(Value), ctypes.POINTER(Date)]
    lib.lbug_value_get_date.restype = ctypes.c_int
    lib.lbug_prepared_statement_bind_interval.argtypes = [statement, ctypes.c_char_p, Interval]
    lib.lbug_prepared_statement_bind_interval.restype = ctypes.c_int
    lib.lbug_value_get_interval.argtypes = [ctypes.POINTER(Value), ctypes.POINTER(Interval)]
    lib.lbug_value_get_interval.restype = ctypes.c_int
    lib.lbug_value_to_string.argtypes = [ctypes.POINTER(Value)]
    lib.lbug_prepared_statement_bind_string.argtypes = [statement, ctypes.c_char_p, ctypes.c_char_p]
    lib.lbug_prepared_statement_bind_value.argtypes = [
        statement, ctypes.c_char_p, ctypes.POINTER(Value)
    ]
    for name in ("bool", "date", "string", "value"):
        getattr(lib, f"lbug_prepared_statement_bind_{name}").restype = ctypes.c_int
    lib.lbug_value_create_null.restype = ctypes.POINTER(Value)
    lib.lbug_value_create_int128.argtypes = [Int128]
    lib.lbug_value_create_int128.restype = ctypes.POINTER(Value)
    lib.lbug_value_create_decimal.argtypes = [ctypes.c_char_p, ctypes.c_uint32, ctypes.c_uint32]
    lib.lbug_value_create_decimal.restype = ctypes.POINTER(Value)
    lib.lbug_value_get_int128.argtypes = [ctypes.POINTER(Value), ctypes.POINTER(Int128)]
    lib.lbug_value_get_int128.restype = ctypes.c_int
    lib.lbug_value_get_decimal_as_string.argtypes = [
        ctypes.POINTER(Value), ctypes.POINTER(ctypes.c_void_p)
    ]
    lib.lbug_value_get_decimal_as_string.restype = ctypes.c_int
    lib.lbug_value_destroy.argtypes = [ctypes.POINTER(Value)]
    value_pointer = ctypes.POINTER(Value)
    for name, c_type in (("bool", ctypes.c_bool), ("int64", ctypes.c_int64),
                         ("double", ctypes.c_double)):
        create = getattr(lib, f"lbug_value_create_{name}")
        create.argtypes = [c_type]
        create.restype = value_pointer
    lib.lbug_value_create_string.argtypes = [ctypes.c_char_p]
    lib.lbug_value_create_string.restype = value_pointer
    lib.lbug_value_create_list.argtypes = [
        ctypes.c_uint64, ctypes.POINTER(value_pointer), ctypes.POINTER(value_pointer)
    ]
    lib.lbug_value_create_list.restype = ctypes.c_int
    return lib


def create_list_value(lib, elements: list):
    """A native list value of JSON elements (change 156.3): null, bool, int as INT64, float as
    DOUBLE, str and nested lists, typed by native lbug_value_create_list; None if native rejects
    the element types."""
    created = []
    for element in elements:
        if element is None:
            created.append(lib.lbug_value_create_null())
        elif isinstance(element, bool):
            created.append(lib.lbug_value_create_bool(element))
        elif isinstance(element, int):
            created.append(lib.lbug_value_create_int64(element))
        elif isinstance(element, float):
            created.append(lib.lbug_value_create_double(element))
        elif isinstance(element, str):
            created.append(lib.lbug_value_create_string(element.encode()))
        else:
            child = create_list_value(lib, element)
            if child is None:
                for value in created:
                    lib.lbug_value_destroy(value)
                return None
            created.append(child)
    value_pointer = ctypes.POINTER(Value)
    array = (value_pointer * len(created))(*created) if created else None
    out = value_pointer()
    state = lib.lbug_value_create_list(len(created), array, ctypes.byref(out))
    for value in created:
        lib.lbug_value_destroy(value)
    return out if state == 0 else None


def bind_parameters(lib, statement: PreparedStatement, parameters: dict) -> None:
    """Bind `{name: {type: value}}` through the typed C API calls; `ANY` is an untyped null."""
    import datetime

    for name, typed in parameters.items():
        ((type_name, value),) = typed.items()
        key = name.encode()
        if type_name == "BOOL":
            state = lib.lbug_prepared_statement_bind_bool(ctypes.byref(statement), key, value)
        elif type_name in INTEGER_BIND_TYPES:
            c_type = INTEGER_BIND_TYPES[type_name]
            if c_type(value).value != value:
                raise SystemExit(f"parameter {name}: {value} is outside the {type_name} range")
            bind = getattr(lib, f"lbug_prepared_statement_bind_{type_name.lower()}")
            state = bind(ctypes.byref(statement), key, value)
        elif type_name in FLOATING_TYPES:
            if type_name == "FLOAT" and ctypes.c_float(value).value != value:
                raise SystemExit(f"parameter {name}: {value} is not exactly a FLOAT")
            bind = getattr(lib, f"lbug_prepared_statement_bind_{type_name.lower()}")
            state = bind(ctypes.byref(statement), key, value)
        elif type_name == "DATE":
            days = (datetime.date.fromisoformat(value) - datetime.date(1970, 1, 1)).days
            state = lib.lbug_prepared_statement_bind_date(ctypes.byref(statement), key, Date(days))
        elif type_name in TIMESTAMP_SUFFIXES:
            if not -(2**63) <= value < 2**63:
                raise SystemExit(f"parameter {name}: {value} is outside the {type_name} range")
            bind = getattr(lib, f"lbug_prepared_statement_bind_timestamp{TIMESTAMP_SUFFIXES[type_name]}")
            state = bind(ctypes.byref(statement), key, Timestamp(value))
        elif type_name == "INTERVAL":
            months, days, micros = value
            if not (-(2**31) <= months < 2**31 and -(2**31) <= days < 2**31
                    and -(2**63) <= micros < 2**63):
                raise SystemExit(f"parameter {name}: {value} is outside the INTERVAL field ranges")
            state = lib.lbug_prepared_statement_bind_interval(
                ctypes.byref(statement), key, Interval(months, days, micros)
            )
        elif type_name == "STRING":
            state = lib.lbug_prepared_statement_bind_string(
                ctypes.byref(statement), key, value.encode()
            )
        elif type_name == "ANY":
            null = lib.lbug_value_create_null()
            state = lib.lbug_prepared_statement_bind_value(ctypes.byref(statement), key, null)
            lib.lbug_value_destroy(null)
        elif type_name == "INT128":
            if not -(2**127) <= value < 2**127:
                raise SystemExit(f"parameter {name}: {value} is outside the INT128 range")
            words = Int128(value & (2**64 - 1), value >> 64)
            created = lib.lbug_value_create_int128(words)
            state = lib.lbug_prepared_statement_bind_value(ctypes.byref(statement), key, created)
            lib.lbug_value_destroy(created)
        elif type_name == "LIST":
            created = create_list_value(lib, value)
            if created is None:
                raise SystemExit(f"parameter {name}: native rejects the list's element types")
            state = lib.lbug_prepared_statement_bind_value(ctypes.byref(statement), key, created)
            lib.lbug_value_destroy(created)
        elif DECIMAL_TYPE.fullmatch(type_name):
            precision, scale = map(int, DECIMAL_TYPE.fullmatch(type_name).groups())
            created = lib.lbug_value_create_decimal(value.encode(), precision, scale)
            if not created:
                raise SystemExit(f"parameter {name}: {value} is not a valid {type_name}")
            state = lib.lbug_prepared_statement_bind_value(ctypes.byref(statement), key, created)
            lib.lbug_value_destroy(created)
        else:
            raise SystemExit(f"parameter {name}: unknown type {type_name}")
        if state != 0:
            raise SystemExit(f"binding parameter {name} failed")


def floating_bits(lib, value: Value, type_name: str) -> str:
    """The raw IEEE bits of a non-null FLOAT or DOUBLE value as lowercase hex (8 or 16 digits).

    Reads through lbug_value_get_float/_double, never through the value's text, which loses
    precision.
    """
    import struct

    c_type = FLOATING_TYPES[type_name]
    out = c_type()
    get = getattr(lib, f"lbug_value_get_{type_name.lower()}")
    if get(ctypes.byref(value), ctypes.byref(out)) != 0:
        raise SystemExit(f"lbug_value_get_{type_name.lower()} failed")
    # Read the stored little-endian bytes: converting to a Python float would quiet a
    # signalling FLOAT NaN.
    return bytes(out)[::-1].hex()


def timestamp_raw(lib, value: Value, type_name: str) -> int:
    """The stored int64 count of a non-null timestamp value, read through the exact-type getter."""
    out = Timestamp()
    get = getattr(lib, f"lbug_value_get_timestamp{TIMESTAMP_SUFFIXES[type_name]}")
    if get(ctypes.byref(value), ctypes.byref(out)) != 0:
        raise SystemExit(f"lbug_value_get_timestamp{TIMESTAMP_SUFFIXES[type_name]} failed")
    return out.value


def date_raw(lib, value: Value) -> int:
    """The stored day count of a non-null DATE value."""
    out = Date()
    if lib.lbug_value_get_date(ctypes.byref(value), ctypes.byref(out)) != 0:
        raise SystemExit("lbug_value_get_date failed")
    return out.days


def interval_raw(lib, value: Value) -> tuple[int, int, int]:
    """The stored (months, days, micros) of a non-null INTERVAL value."""
    out = Interval()
    if lib.lbug_value_get_interval(ctypes.byref(value), ctypes.byref(out)) != 0:
        raise SystemExit("lbug_value_get_interval failed")
    return out.months, out.days, out.micros


def value_text(lib, value: Value) -> str:
    """Native's value text (Value::toString) through lbug_value_to_string."""
    return string_result(lib, lib.lbug_value_to_string(ctypes.byref(value)))


def int128_text(lib, value: Value) -> str:
    """The exact decimal text of a non-null INT128 value, read as words, not through its text."""
    out = Int128()
    if lib.lbug_value_get_int128(ctypes.byref(value), ctypes.byref(out)) != 0:
        raise SystemExit("lbug_value_get_int128 failed")
    return str((out.high << 64) | out.low)


def decimal_text(lib, value: Value) -> str:
    """Native's text of a non-null DECIMAL value through lbug_value_get_decimal_as_string."""
    pointer = ctypes.c_void_p()
    if lib.lbug_value_get_decimal_as_string(ctypes.byref(value), ctypes.byref(pointer)) != 0:
        raise SystemExit("lbug_value_get_decimal_as_string failed")
    return string_result(lib, pointer.value)


def column_types(lib, result: QueryResult) -> list[str]:
    """The logical type name of each result column."""
    names = []
    for index in range(lib.lbug_query_result_get_num_columns(ctypes.byref(result))):
        data_type = LogicalType()
        lib.lbug_query_result_get_column_data_type(ctypes.byref(result), ctypes.c_uint64(index),
                                                   ctypes.byref(data_type))
        code = lib.lbug_data_type_get_id(ctypes.byref(data_type))
        lib.lbug_data_type_destroy(ctypes.byref(data_type))
        names.append(DATA_TYPE_NAMES.get(code, f"UNKNOWN({code})"))
    return names


def column_names(lib, result: QueryResult) -> list[str]:
    names = []
    for index in range(lib.lbug_query_result_get_num_columns(ctypes.byref(result))):
        pointer = ctypes.c_void_p()
        lib.lbug_query_result_get_column_name(ctypes.byref(result), ctypes.c_uint64(index),
                                              ctypes.byref(pointer))
        names.append(string_result(lib, pointer.value))
    return names


def arrow_formats(lib, result: QueryResult) -> list[str]:
    """The Arrow format string of each result column, such as `d:18,2` for DECIMAL(18,2)."""
    schema = ArrowSchema()
    if lib.lbug_query_result_get_arrow_schema(ctypes.byref(result), ctypes.byref(schema)) != 0:
        raise SystemExit("lbug_query_result_get_arrow_schema failed")
    try:
        return [schema.children[i].contents.format.decode() for i in range(schema.n_children)]
    finally:
        if schema.release:
            schema.release(ctypes.byref(schema))


def arrow_schema_tree(lib, result: QueryResult) -> list[dict]:
    """Each result column's Arrow field: name, format, metadata presence, and children, recursively."""
    schema = ArrowSchema()
    if lib.lbug_query_result_get_arrow_schema(ctypes.byref(result), ctypes.byref(schema)) != 0:
        raise SystemExit("lbug_query_result_get_arrow_schema failed")

    def node(field: ArrowSchema) -> dict:
        return {
            "name": field.name.decode() if field.name else None,
            "format": field.format.decode(),
            "hasMetadata": bool(field.metadata),
            "children": [node(field.children[i].contents) for i in range(field.n_children)],
        }

    try:
        return [node(schema.children[i].contents) for i in range(schema.n_children)]
    finally:
        if schema.release:
            schema.release(ctypes.byref(schema))


def arrow_first_row_bytes(lib, result: QueryResult, width: int) -> list[str]:
    """The data-buffer bytes of the first row of each column of the next Arrow chunk, as
    lowercase hex in buffer order; every column must be fixed-width with `width` bytes."""
    array = ArrowArray()
    lib.lbug_query_result_get_next_arrow_chunk.argtypes = [
        ctypes.POINTER(QueryResult), ctypes.c_int64, ctypes.POINTER(ArrowArray)
    ]
    if lib.lbug_query_result_get_next_arrow_chunk(ctypes.byref(result), 1, ctypes.byref(array)) != 0:
        raise SystemExit("lbug_query_result_get_next_arrow_chunk failed")
    try:
        values = []
        for index in range(array.n_children):
            child = array.children[index].contents
            start = child.buffers[1] + (array.offset + child.offset) * width
            values.append(ctypes.string_at(start, width).hex())
        return values
    finally:
        if array.release:
            array.release(ctypes.byref(array))


def version(lib) -> str:
    # Ownership of the version string is undocumented; the short-lived worker does not free it.
    return ctypes.string_at(lib.lbug_get_version()).decode()


def open_in_memory(lib) -> tuple[Handle, Handle]:
    config = lib.lbug_default_system_config()
    config.buffer_pool_size = 64 << 20
    config.max_num_threads = 1
    config.max_db_size = 1 << 30
    database = Handle()
    connection = Handle()
    if lib.lbug_database_init(b":memory:", config, ctypes.byref(database)) != 0:
        raise SystemExit("lbug_database_init failed")
    if lib.lbug_connection_init(ctypes.byref(database), ctypes.byref(connection)) != 0:
        raise SystemExit("lbug_connection_init failed")
    return database, connection


def close(lib, database: Handle, connection: Handle) -> None:
    lib.lbug_connection_destroy(ctypes.byref(connection))
    lib.lbug_database_destroy(ctypes.byref(database))


def string_result(lib, pointer: int) -> str:
    text = ctypes.string_at(pointer).decode()
    lib.lbug_destroy_string(ctypes.c_void_p(pointer))
    return text
