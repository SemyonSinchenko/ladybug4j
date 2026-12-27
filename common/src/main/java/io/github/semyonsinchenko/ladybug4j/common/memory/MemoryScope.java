package io.github.semyonsinchenko.ladybug4j.common.memory;

import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemoryLeakException;
import java.util.ArrayList;
import java.util.List;

/**
 * A named, hierarchical responsibility tracker for owners and leases. Query, worker, pool, sink,
 * page-pin, and client-result lifetimes each get one scope. Scopes register their children and
 * close in reverse registration order; closing a non-result scope closes the resources it still
 * owns, closes every lease that escaped normal close (so no native memory outlives the scope), and
 * then raises {@link MemoryLeakException} naming the escaped leases. {@code RESULT} scopes neither
 * close nor report their outstanding leases: a completed result handoff is the one legitimate way a
 * lease outlives its producer.
 *
 * <p>Lock order: scope locks are taken before owner locks everywhere, and {@link #transferToResult}
 * is the only path that holds two scope monitors at once (the result scope's before the source's).
 * Leases unregister outside their owner lock; a lease closing concurrently with scope close may
 * therefore be reported as a leak even though its cleanup also completes deterministically.
 *
 * <p>Registration and unregistration of owners and leases are constant time: each resident keeps
 * its slot in the scope's {@link ResidentSlots} table, and close paths still visit residents in
 * registration order.
 *
 * <p>Lifetime: query scopes live for one execution, worker scopes for one task ({@code
 * EXECUTION_GLOBAL}/{@code WORKER_LOCAL}). A worker scope, and any ancestor whose close reaches it,
 * may close on another thread only after the worker has finished using it, in particular after its
 * last {@link WorkerMemoryCredit#reserve(long)}, and only once a happens-before edge such as a
 * successful join orders that use before the close. If the worker cannot be joined, leave the scope
 * open and report the failure rather than closing it under a running worker.
 */
public final class MemoryScope implements AutoCloseable {

  private final String name;
  private final ScopeRole role;
  private final MemoryScope parent;
  // Open children only: a closing child unregisters itself, so scopes created per run or per block
  // do not accumulate in a long-lived parent.
  private final ResidentSlots<MemoryScope> children = new ResidentSlots<>();
  private final ResidentSlots<MemoryOwner> owners = new ResidentSlots<>();
  private final ResidentSlots<BufferLease> leases = new ResidentSlots<>();
  private final List<WorkerMemoryCredit> credits = new ArrayList<>();
  // Written under this scope's lock; volatile so that isClosed, called per scan batch, reads it
  // without taking the lock.
  private volatile boolean closed;
  // This scope's slot in its parent's children; guarded by the parent's monitor.
  private int parentSlot = -1;
  // Every owner allocated in this scope or a child created after marking is
  // spillable state, so it never joins an execution region.
  private volatile boolean spillable;
  // Whether this scope's spillable state is one spill unit, and its unit once a member joined;
  // the unit is guarded by this scope's monitor.
  private volatile boolean spillUnitScope;
  private SpillUnit spillUnit;

  private MemoryScope(String name, ScopeRole role, MemoryScope parent) {
    this.name = name;
    this.role = role;
    this.parent = parent;
  }

  /** Creates a root scope. */
  public static MemoryScope create(String name, ScopeRole role) {
    return new MemoryScope(name, role, null);
  }

  /** Creates a child scope registered with this scope. */
  public synchronized MemoryScope createChild(String name, ScopeRole role) {
    ensureOpen();
    MemoryScope child = new MemoryScope(name, role, this);
    child.spillable = spillable;
    child.parentSlot = children.add(child);
    return child;
  }

  /** The scope name used in diagnostics. */
  public String name() {
    return name;
  }

  /** The scope role. */
  public ScopeRole role() {
    return role;
  }

  /**
   * Marks this scope's state spillable: every later allocation in it, and in children created after
   * this call, uses an owner arena, never an execution-region member, so a spilled or released
   * buffer returns its bytes to the budget at once. Call before the first allocation.
   */
  public void markSpillable() {
    spillable = true;
  }

  /** Whether {@link #markSpillable()} was called on this scope or on its parent before creation. */
  public boolean isSpillable() {
    return spillable;
  }

  /**
   * Marks this scope's state spillable ({@link #markSpillable()}) and one spill unit: state that is
   * spilled or dropped as a whole, such as one run, and whose owners close with this scope or
   * before it. Under an execution-region governor its allocations below the region's size
   * threshold, up to the region's unit cap, share one segment scope ({@link SpillUnit}): a closed
   * buffer's bytes stay reserved until this scope has closed and its last buffer is released, and
   * then return at once, before the execution ends. Children are spillable but not part of the
   * unit. Call before the first allocation.
   */
  public void markSpillUnit() {
    spillable = true;
    spillUnitScope = true;
  }

  /** Whether {@link #markSpillUnit()} was called on this scope. */
  public boolean isSpillUnit() {
    return spillUnitScope;
  }

  /**
   * This spill-unit scope's unit in {@code region}, opened at its first member; {@code null} once
   * the scope has closed or the region has ended.
   */
  synchronized SpillUnit spillUnit(ExecutionRegion region) {
    if (closed) {
      return null;
    }
    if (spillUnit == null) {
      spillUnit = region.openUnit();
    }
    return spillUnit;
  }

  /** Whether {@link #close()} has won. */
  public boolean isClosed() {
    return closed;
  }

  /** The open child scopes in registration order; diagnostic only. */
  public synchronized List<MemoryScope> children() {
    return List.copyOf(children.inRegistrationOrder());
  }

  /** The number of leases currently registered; diagnostic only. */
  public synchronized int registeredLeases() {
    return leases.size();
  }

  /**
   * Creates the bounded allocation credit of this worker scope, drawing on {@code governor}. The
   * scope returns the credit's unused bytes to the governor when it closes, on every close path,
   * after its owners have closed. The credit is not thread-safe: close this scope only after the
   * worker's last reserve has happened-before the close (see the class documentation).
   *
   * @throws IllegalStateException if this scope has closed
   * @throws IllegalArgumentException if this scope is not a {@code WORKER} scope
   */
  public synchronized WorkerMemoryCredit createWorkerCredit(MemoryGovernor governor) {
    ensureOpen();
    if (role != ScopeRole.WORKER) {
      throw new IllegalArgumentException("worker credit requires a WORKER scope, got " + role);
    }
    if (governor == null) {
      throw new IllegalArgumentException("governor");
    }
    WorkerMemoryCredit credit = new WorkerMemoryCredit(governor);
    credits.add(credit);
    return credit;
  }

  /** The number of owners currently registered; diagnostic only. */
  public synchronized int registeredOwners() {
    return owners.size();
  }

  synchronized void register(MemoryOwner owner) {
    ensureOpen();
    owner.scopeSlot = owners.add(owner);
  }

  synchronized void register(BufferLease lease) {
    ensureOpen();
    lease.scopeSlot = leases.add(lease);
    lease.registeredIn(this);
  }

  synchronized void unregister(MemoryOwner owner) {
    owners.remove(owner.scopeSlot, owner);
  }

  synchronized void unregister(BufferLease lease) {
    leases.remove(lease.scopeSlot, lease);
  }

  /**
   * Transfers responsibility for every owner still registered here into the {@code RESULT} scope
   * {@code resultScope}, all-or-nothing: each owner is retained into the result scope first; if any
   * retain fails, the already-created result retains close again and this scope keeps full
   * responsibility. After success, closing this scope can neither invalidate nor leak the
   * transferred buffers; they remain readable until {@code resultScope} closes. The created retains
   * belong to the result holder, which closes them before the result scope itself closes.
   *
   * @throws IllegalStateException if an owner is an execution-region member; nothing moved
   */
  public List<BufferLease> transferToResult(MemoryScope resultScope) {
    if (resultScope.role() != ScopeRole.RESULT) {
      throw new IllegalArgumentException(
          "result transfer requires a RESULT scope, got " + resultScope.role());
    }
    if (resultScope == this) {
      throw new IllegalArgumentException(
          "scope '" + name + "' cannot transfer into itself; use a distinct RESULT scope");
    }
    List<MemoryOwner> transferred;
    synchronized (this) {
      ensureOpen();
      transferred = owners.inRegistrationOrder();
    }
    for (MemoryOwner owner : transferred) {
      synchronized (owner) {
        owner.ensureNotRegionMember("transferred to a result");
      }
    }
    List<BufferLease> resultRetains = new ArrayList<>(transferred.size());
    RuntimeException failure = null;
    try {
      // Phase one: retain every owner into the result scope before any responsibility moves.
      for (MemoryOwner owner : transferred) {
        resultRetains.add(owner.lease(resultScope));
      }
      // Phase two: move the ownership records as one critical section under both scope monitors
      // (result scope first, the only nested scope order). A result-scope close therefore
      // observes the move all-or-nothing: either it runs entirely (every owner removed from the
      // source and registered there), or the result scope had already closed before the monitor
      // was acquired and the up-front check fails, so no ownership record has moved.
      synchronized (resultScope) {
        synchronized (this) {
          resultScope.ensureOpen();
          for (MemoryOwner owner : transferred) {
            // Remove first: the owner's slot field moves to its new scope's table.
            owners.remove(owner.scopeSlot, owner);
            resultScope.register(owner);
            owner.transferScope(resultScope);
          }
        }
      }
    } catch (RuntimeException rollback) {
      failure = rollback;
      // Nothing moved (see phase two), so closing every created result retain leaves this scope
      // with full responsibility again.
      for (BufferLease retain : resultRetains) {
        try {
          retain.close();
        } catch (RuntimeException suppressed) {
          failure.addSuppressed(suppressed);
        }
      }
    }
    if (failure != null) {
      throw failure;
    }
    return resultRetains;
  }

  @Override
  public void close() {
    RuntimeException primaryFailure = null;
    List<MemoryScope> childrenToClose;
    List<MemoryOwner> ownersToClose;
    List<WorkerMemoryCredit> creditsToClose;
    synchronized (this) {
      if (closed) {
        return;
      }
      closed = true;
      childrenToClose = children.inRegistrationOrder();
      children.clear();
      ownersToClose = owners.inRegistrationOrder();
      owners.clear();
      creditsToClose = List.copyOf(credits);
      credits.clear();
    }
    if (parent != null) {
      parent.childClosing(this);
    }
    // Close children first (reverse registration order), then owners (reverse registration order),
    // keeping the first failure as the root and attaching the rest as suppressed diagnostics.
    for (int i = childrenToClose.size() - 1; i >= 0; i--) {
      try {
        childrenToClose.get(i).close();
      } catch (Throwable failure) {
        primaryFailure = attach(primaryFailure, failure);
      }
    }
    for (int i = ownersToClose.size() - 1; i >= 0; i--) {
      try {
        ownersToClose.get(i).close();
      } catch (Throwable failure) {
        primaryFailure = attach(primaryFailure, failure);
      }
    }
    // Credit returns after the owners closed, and on every path: it holds budget, not bytes.
    for (WorkerMemoryCredit credit : creditsToClose) {
      credit.close();
    }
    List<Long> leakedAllocations = closeAndCollectLeakedLeases(primaryFailure);
    SpillUnit unit;
    synchronized (this) {
      unit = spillUnit;
    }
    if (unit != null) {
      try {
        unit.scopeClosed();
      } catch (RuntimeException failure) {
        primaryFailure = attach(primaryFailure, failure);
      }
    }
    if (primaryFailure != null) {
      if (!leakedAllocations.isEmpty()) {
        primaryFailure.addSuppressed(new MemoryLeakException(name, leakedAllocations));
      }
      throw primaryFailure;
    }
    if (!leakedAllocations.isEmpty() && role != ScopeRole.RESULT) {
      throw new MemoryLeakException(name, leakedAllocations);
    }
  }

  private synchronized void childClosing(MemoryScope child) {
    children.remove(child.parentSlot, child);
  }

  /**
   * Closes every lease still registered here so no native memory outlives the scope, and returns
   * the allocation identifiers of the leases that had escaped normal close. {@code RESULT} scopes
   * neither close nor report: their outstanding leases are the result holder's authority.
   * Publication retains are deliberately not scope residents: published authority legitimately
   * outlives a discarded pool slot's scope, and the owner's lease state machine defers physical
   * release until each retain closes.
   */
  private List<Long> closeAndCollectLeakedLeases(RuntimeException primaryFailure) {
    List<BufferLease> outstanding;
    synchronized (this) {
      outstanding = leases.inRegistrationOrder();
      leases.clear();
    }
    List<Long> leaked = new ArrayList<>();
    if (role == ScopeRole.RESULT) {
      return leaked;
    }
    for (BufferLease lease : outstanding) {
      if (lease.isClosed()) {
        continue;
      }
      leaked.add(lease.allocationId());
      try {
        // Deterministic cleanup precedes the report: the escaped lease's Arrow reference and
        // arena are released here, so a closed scope leaves no live bytes behind.
        lease.close();
      } catch (RuntimeException suppressed) {
        if (primaryFailure != null) {
          primaryFailure.addSuppressed(suppressed);
        }
      }
    }
    return leaked;
  }

  private static RuntimeException attach(RuntimeException primary, Throwable next) {
    if (primary == null) {
      return next instanceof RuntimeException runtime ? runtime : new IllegalStateException(next);
    }
    primary.addSuppressed(next);
    return primary;
  }

  private void ensureOpen() {
    if (closed) {
      throw new IllegalStateException("memory scope '" + name + "' is closed");
    }
  }
}
