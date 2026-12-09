## 1. Hash table runs with chain links and list groups

- [x] 1.1 `HashTable.enableSpill` accepts chained tables and list groups; spill columns are the list starts, list counts and state columns from `listStartBase`; restored chunks get the chained region layout
- [x] 1.2 Seals hand a partition's list stores to its run and open new ones; open bytes and growth count list stores
- [x] 1.3 `HashTableRun` writes, restores and releases one stream per list group; `WorkerPartition.close` closes stores of runs not dropped
- [x] 1.4 Rename `AggregateConsumer` to `HashTableConsumer` with a name prefix

## 2. Join build and deferred finalize

- [x] 2.1 `HashJoinBuild` enables spilling with an `OperatorSpill` on the table, registers a consumer per worker, checks the grant per batch, finishes at combine, drops in close; `spillable()` true
- [x] 2.2 Join finalize with spilling merges without reading and defers the probe structure; `HashTable.close` drops runs first
- [x] 2.3 Probe plan: `planPasses` (D3), `loadPass`, sub-partition pass tables with list copies (D6), spillable scopes for directories and read-backs (D7)

## 3. Probe filter and pass re-execution

- [x] 3.1 `PassFilter`; flat-key and unflat-key probes filter per D5 in all four modes
- [x] 3.2 `PhysicalOperator.repeatableSource`; `ExecutionContext.workerSlots`; sinks size worker slots from it
- [x] 3.3 `Task` plans passes, runs workers per pass with fresh source state, archives the sink's finished consumers between passes (`passEnded`), skips later passes on completion, finalizes once; `StreamingTask` loads awaiting tables whole
- [x] 3.4 `SPILL_PROBE_PASSES` profile counter

## 4. Support, tests, gates

- [x] 4.1 Support entries (`HASH_JOIN`, `MemoryPlanner`, `SpillableConsumer`), contract texts, architecture map and ownership rows; regenerate `support-matrix.json` and `build-manifest.json`
- [x] 4.2 `JoinSpillQueriesTest`: inner, left, mark, count, multi-key, list payloads, sub-partition passes, SIP, root-pipeline read-back and its memory failure, cancellation; no spill file left
- [x] 4.3 Processor tests: pass filter (`PassFilterTest`); list-group runs are covered end to end by the left join's list payload build in `JoinSpillQueriesTest`
- [ ] 4.4 Gates on AWS: `checkFormat`, `check`; smoke with spilling off against the base
