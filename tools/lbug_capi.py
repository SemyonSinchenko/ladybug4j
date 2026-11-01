"""ctypes layouts and helpers for the released Ladybug v0.22.1 `liblbug` C API.

Imported only inside the oracle worker functions of the fixture generators. Importing
ctypes opens the process handle (audit event `ctypes.dlopen`), which offline_check.py
rejects, so no `--check` path may import this module.
"""

from __future__ import annotations

import ctypes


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
    return lib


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
