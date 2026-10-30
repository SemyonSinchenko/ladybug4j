# Native checkpoint compatibility record

One-off run of `native-check/run.sh` against the released `lbug_cli` `v0.21.1` binary, outside
`check`. No Gradle task references the script.

- Asset: `https://github.com/LadybugDB/ladybug/releases/download/v0.21.1/lbug_cli-linux-x86_64.tar.gz`
- Asset SHA-256: `4c33bfaba2c0f835bdfb3fd518585c9515d9e1ab53d942452c1e2e71945dacac` (10064158 bytes),
  the same asset as `fixtures/native-v47/manifest.json`; the binary reports `Lbug 0.21.1`.
- Kernel: `Linux 7.2.11-200.fc44.x86_64 x86_64` (dev container, Ubuntu 26.04 userland).
- Filesystems: run 1 on `overlayfs` (container `/tmp`), run 2 on `btrfs` (host bind mount, via
  `TMPDIR`). Both runs observed the same outcomes.
- Command: `JAVA=/usr/lib/jvm/temurin-25-jdk-amd64/bin/java native-check/run.sh <output>`, run 2
  with `TMPDIR=<repo>/build/native-check-tmp` in addition.

The database is built by `lbug_cli` (node table `T`, three rows), then held open by
`CheckpointHolder.java` (Ladybug4j over the main fat jar). Each step is a separate `lbug_cli`
read-write session run while Ladybug4j keeps the database open; after each step the next
Ladybug4j query reports the outcome.

## Observations

| Step | Native session | Native exit | Main file afterwards | Siblings | Next Ladybug4j query |
| --- | --- | --- | --- | --- | --- |
| (a) | read-write open, `RETURN 1;`, no write | 0 | same inode and size; modification time and page 0 changed | none | `LBJ-storage-database-changed` (changed: modified time, header) |
| (a') | — | — | — | — | after `reopen`: OK, 3 rows |
| (b) | `CALL auto_checkpoint=false; CALL force_checkpoint_on_close=false; CREATE (:T {id: 100});` | 0 | unchanged (inode, size, modification time, page 0) | `db.wal` | `LBJ-storage-pending-artifacts` (active WAL) |
| (c) | `CREATE (:T {id: 101}); CHECKPOINT;` | 0 | same inode; size 65536 → 94208; modification time and page 0 changed | none (WAL checkpointed and removed) | `LBJ-storage-database-changed` (changed: size, modified time, header); the following query reports the stale state |

## Conclusions

- A native read-write open succeeds while Ladybug4j has the database open: every native session
  exited 0, and Ladybug4j takes no lock.
- A native commit plus `CHECKPOINT` makes the next Ladybug4j validation fail with
  `LBJ-storage-database-changed`, naming size, modification time, and header.
- A native commit without a checkpoint did not change the main file in this run (no optimistic
  page write for a one-row insert); the WAL it left is refused by the unchanged pending-artifact
  policy.
- A native read-write session that writes nothing still rewrites the header on close: `v0.21.1`
  checkpoints on close by default (`force_checkpoint_on_close`, `Database::~Database` in
  `src/main/database.cpp`), and that checkpoint writes a new database header. Ladybug4j then marks
  the database stale. This is a spurious refusal, never a mixed result; the support-matrix scope
  states it next to the optimistic-write case.

## Raw output, run 1 (overlayfs)

```text
# native-check run 2026-10-30T09:52:59Z
asset: https://github.com/LadybugDB/ladybug/releases/download/v0.21.1/lbug_cli-linux-x86_64.tar.gz
asset sha256: 4c33bfaba2c0f835bdfb3fd518585c9515d9e1ab53d942452c1e2e71945dacac (10064158 bytes); reported version: Lbug 0.21.1
kernel: Linux 7.2.11-200.fc44.x86_64 x86_64
filesystem: overlayfs (overlay)
  file: inode 61531521 size 65536 mtime 1793353979.269956400 page0-sha256 c6e8c52dae1b56ec
  siblings:
ladybug4j opened the database
  ladybug4j query: OK rows=3
## (a) native read-write open, no write
  file: inode 61531521 size 65536 mtime 1793353980.205850800 page0-sha256 a5aff9a6a6f014fa
  siblings:
  ladybug4j query: FAIL LBJ-storage-database-changed LBJ-storage-database-changed: database file /tmp/tmp.LJ5RHsx77y/db changed since it was opened (changed: modified time, header); results would mix checkpoints, so reopen the database
  ladybug4j reopen: REOPENED
  ladybug4j query: OK rows=3
## (b) native commit without checkpoint
  file: inode 61531521 size 65536 mtime 1793353980.205850800 page0-sha256 a5aff9a6a6f014fa
  siblings: db.wal
  ladybug4j query: FAIL LBJ-storage-pending-artifacts database /tmp/tmp.LJ5RHsx77y/db has pending write-ahead artifacts (active-wal at /tmp/tmp.LJ5RHsx77y/db.wal); normal open refuses because W0 read-only inspection does not replay or recover. Inspect the artifacts read-only instead, or remove them after confirming native recovery is not needed.
## (c) native commit and CHECKPOINT
  file: inode 61531521 size 94208 mtime 1793353980.618014300 page0-sha256 285c160b316f7352
  siblings:
  ladybug4j query: FAIL LBJ-storage-database-changed LBJ-storage-database-changed: database file /tmp/tmp.LJ5RHsx77y/db changed since it was opened (changed: size, modified time, header); results would mix checkpoints, so reopen the database
  ladybug4j query: FAIL LBJ-storage-database-changed LBJ-storage-database-changed: database file /tmp/tmp.LJ5RHsx77y/db changed earlier and is stale (changed: size, modified time, header); results would mix checkpoints, so reopen the database
holder stderr: WARNING: Using incubator modules: jdk.incubator.vector SLF4J(W): No SLF4J providers were found. SLF4J(W): Defaulting to no-operation (NOP) logger implementation SLF4J(W): See https://www.slf4j.org/codes.html#noProviders for further details. WARNING: A terminally deprecated method in sun.misc.Unsafe
```

## Raw output, run 2 (btrfs)

```text
# native-check run 2026-10-30T09:53:20Z
asset: https://github.com/LadybugDB/ladybug/releases/download/v0.21.1/lbug_cli-linux-x86_64.tar.gz
asset sha256: 4c33bfaba2c0f835bdfb3fd518585c9515d9e1ab53d942452c1e2e71945dacac (10064158 bytes); reported version: Lbug 0.21.1
kernel: Linux 7.2.11-200.fc44.x86_64 x86_64
filesystem: btrfs (/dev/mapper/luks-38564c27-73d4-4f30-910c-74d9e8c1d043)
  file: inode 61531719 size 65536 mtime 1793354000.484164500 page0-sha256 93581f87f44fd895
  siblings:
ladybug4j opened the database
  ladybug4j query: OK rows=3
## (a) native read-write open, no write
  file: inode 61531719 size 65536 mtime 1793354001.387089000 page0-sha256 57498eb99ddc1e00
  siblings:
  ladybug4j query: FAIL LBJ-storage-database-changed LBJ-storage-database-changed: database file <repo>/build/native-check-tmp/tmp.IrggAGR3za/db changed since it was opened (changed: modified time, header); results would mix checkpoints, so reopen the database
  ladybug4j reopen: REOPENED
  ladybug4j query: OK rows=3
## (b) native commit without checkpoint
  file: inode 61531719 size 65536 mtime 1793354001.387089000 page0-sha256 57498eb99ddc1e00
  siblings: db.wal
  ladybug4j query: FAIL LBJ-storage-pending-artifacts database <repo>/build/native-check-tmp/tmp.IrggAGR3za/db has pending write-ahead artifacts (active-wal at <repo>/build/native-check-tmp/tmp.IrggAGR3za/db.wal); normal open refuses because W0 read-only inspection does not replay or recover. Inspect the artifacts read-only instead, or remove them after confirming nati
## (c) native commit and CHECKPOINT
  file: inode 61531719 size 94208 mtime 1793354001.801244500 page0-sha256 54eaa8581c5b54ce
  siblings:
  ladybug4j query: FAIL LBJ-storage-database-changed LBJ-storage-database-changed: database file <repo>/build/native-check-tmp/tmp.IrggAGR3za/db changed since it was opened (changed: size, modified time, header); results would mix checkpoints, so reopen the database
  ladybug4j query: FAIL LBJ-storage-database-changed LBJ-storage-database-changed: database file <repo>/build/native-check-tmp/tmp.IrggAGR3za/db changed earlier and is stale (changed: size, modified time, header); results would mix checkpoints, so reopen the database
holder stderr: WARNING: Using incubator modules: jdk.incubator.vector SLF4J(W): No SLF4J providers were found. SLF4J(W): Defaulting to no-operation (NOP) logger implementation SLF4J(W): See https://www.slf4j.org/codes.html#noProviders for further details. WARNING: A terminally deprecated method in sun.misc.Unsafe
```
