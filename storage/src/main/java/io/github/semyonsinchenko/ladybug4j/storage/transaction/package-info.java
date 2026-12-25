/**
 * Transaction contracts: transactions, read snapshots, and MVCC versioning.
 *
 * <p>Native counterpart: {@code src/transaction} and {@code src/include/transaction} of Ladybug
 * {@code v0.22.1}. Read-only transactions hold one storage read snapshot. Write behavior is a
 * placeholder per the roadmap: write transactions, commit, and rollback raise the stable
 * unsupported-feature diagnostic before any durable state is allocated or published.
 */
package io.github.semyonsinchenko.ladybug4j.storage.transaction;
