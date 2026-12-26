# Proposal

Status: draft stub split from change 015 on 2026-12-25 (015 kept only the optional modules).

## Why

`PlatformSupport.requireSupported` refuses everything but Linux on x86-64, and the Python package's
`check_platform` does the same, although the only format requirement is a little-endian LP64 file
layout. Storage reads go through FFM downcalls into libc (`NativeFile`: `open`, `pread`, `lseek`,
`fcntl`, `close`), which is POSIX only. Change 35.1 rejected a `FileChannel` path by reasoning
(seek and read serialize, hand-off cost); it was never measured.

## What Changes

- Accept any 64-bit little-endian OS and architecture (Linux aarch64, macOS) in `PlatformSupport`
  and the Python runtime check.
- A `FileChannel` positional-read fallback beside the FFM `pread` path, with cooperative
  cancellation and interrupt safety kept, and CI coverage of the fallback.
- A measurement of the fallback against `pread` on the gate hosts before either becomes a default.

## Capabilities

### Modified Capabilities
- `project/build`: platform validation.
- `storage/page-cache`: `FileChannel` fallback.
- `python/embedding`: the platform check.

## Impact

`common` (`PlatformSupport`), `storage` (`NativeFile`), `python/src/ladybug4j/_java_home.py`, CI.
