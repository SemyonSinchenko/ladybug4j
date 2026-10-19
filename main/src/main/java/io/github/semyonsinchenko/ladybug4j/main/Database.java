package io.github.semyonsinchenko.ladybug4j.main;

/**
 * An opened database: the top-level entry contract grouping the catalog, storage, and transaction
 * state.
 *
 * <p>Native counterpart: {@code src/include/main/database.h} and {@code
 * src/include/main/storage_extension.h}. Database open must invoke {@link
 * io.github.semyonsinchenko.ladybug4j.storage.PendingWalArtifacts#requireClean(
 * java.nio.file.Path)} before format, catalog, or query initialization: it refuses when pending WAL
 * or shadow artifacts are present, without mutation. Opening behavior arrives with the storage
 * stages; until then the contract is a placeholder.
 *
 * <p>Lifetime: the opened database coordinates state shared for its sessions ({@code
 * EXECUTION_GLOBAL}) and borrows catalog/storage state that outlives the process ({@code DURABLE}).
 */
public interface Database extends AutoCloseable {}
