"""Importing an Arrow C stream that Java fills into a struct the package allocates.

Per the Arrow C Data Interface member-allocation rule, the consumer allocates only the base
``ArrowArrayStream`` struct; Java, the producer, fills it and owns everything it points to.
pyarrow imports it in the same call, which nulls its ``release``; if the import fails, the
filled struct is released here.
"""

from __future__ import annotations

import ctypes
from collections.abc import Callable

import pyarrow as pa

from . import _jvm
from .errors import Ladybug4jError


class ArrowArrayStream(ctypes.Structure):
    """The Arrow C stream base struct, which the consumer allocates and Java fills."""

    _fields_ = [
        ("get_schema", ctypes.c_void_p),
        ("get_next", ctypes.c_void_p),
        ("get_last_error", ctypes.c_void_p),
        ("release", ctypes.c_void_p),
        ("private_data", ctypes.c_void_p),
    ]


_RELEASE = ctypes.CFUNCTYPE(None, ctypes.c_void_p)


def import_stream(address: int) -> pa.RecordBatchReader:
    """Moves the filled stream struct at ``address`` into pyarrow, which nulls its ``release``."""
    return pa.RecordBatchReader._import_from_c(address)


def import_filled(fill: Callable[[int], None]) -> pa.RecordBatchReader:
    """Allocates a stream struct, lets ``fill(address)`` (a bridge call) fill it, and imports it.

    A failing ``fill`` leaves ``release`` null and raises its own error; a failing import
    releases the filled struct and raises ``LBJ-python-arrow-import``.
    """
    stream = ArrowArrayStream()
    address = ctypes.addressof(stream)
    fill(address)
    try:
        return import_stream(address)
    except Exception as failure:
        if stream.release:
            _RELEASE(stream.release)(address)
        message = (
            f"pyarrow could not import the result stream: {type(failure).__name__}: {failure} "
            f"{_jvm.log_hint()}"
        )
    raise Ladybug4jError("LBJ-python-arrow-import", message)
