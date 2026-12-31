# Proposal: Pin committed binary files

Status: implemented 2026-12-30 at the maintainer's request; awaiting archive.

## Why

The maintainer does not want unreviewed binaries in the repository. Until draft 480 replaces the
committed native fixtures with generated ones, every binary file is pinned by its checksum, so a
new or changed binary cannot be committed without a visible change to one text file in the
repository root.

## What Changes

- `binary-files.sha256` (repository root): `<sha256>  <path>` per binary file of the git index,
  sorted by path (`sha256sum -c` format); 220 files at creation.
- `tools/check_binary_files.py`: checks the staged blobs against the list (new, changed, removed,
  non-canonical list), `--update` rewrites it.
- A local hook in `.pre-commit-config.yaml` (also run by the CI `pre-commit` job with
  `--all-files`), and `make binary-files` / `make check-binary-files`.

## Capabilities

`project/build` (added: "Pinned binary files").
