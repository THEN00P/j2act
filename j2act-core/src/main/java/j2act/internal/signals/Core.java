package j2act.internal.signals;
// Port of @solidjs/signals at 68406c2. Copyright (c) 2023-2025 Ryan Carniato, MIT License; see NOTICE.

import static j2act.internal.signals.Constants.*;

import j2act.internal.signals.Errors.NotReadyError;
import j2act.internal.signals.Node.Compute;
import j2act.internal.signals.Node.Link;
import j2act.internal.signals.Scheduler.Transaction;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * Port of @solidjs/signals core/core.ts at 68406c2: recompute, read, and write. Left out: the shadow seat,
 * strict reads and other dev-only checks, attribution, hydration snapshots and ids.
 */
final class Core {

  static final String PRIMITIVE_IN_FORBIDDEN_SCOPE_MESSAGE =
    "[PRIMITIVE_IN_FORBIDDEN_SCOPE] Cannot create reactive primitives inside createTrackedEffect or owner-backed onSettled";
  static final String REACTIVE_WRITE_IN_OWNED_SCOPE_SIGNAL_MESSAGE =
    "[REACTIVE_WRITE_IN_OWNED_SCOPE] Writing to reactive state inside an owned scope (component, computation) is not allowed."
      + " Move the write outside or set the `ownedWrite` option if this is intentional.";
  static final String REACTIVE_WRITE_IN_OWNED_SCOPE_REFRESH_MESSAGE =
    "[REACTIVE_WRITE_IN_OWNED_SCOPE] Calling refresh() inside an owned scope (component, computation) is not allowed."
      + " Move the invalidation outside pure computation.";
  static final String PRIMITIVE_IN_EFFECT_CALLBACK_MESSAGE =
    "[PRIMITIVE_IN_EFFECT_CALLBACK] Cannot create a memo, effect or root with no owner inside an effect callback.";

  /** Options a node is created with; Solid's NodeOptions. */
  static final class NodeOptions {
    java.util.function.BiPredicate<Object, Object> equals = Node.IS_EQUAL;
    boolean ownedWrite;
    Runnable unobserved;
    boolean lazy;
    boolean sync;
    boolean hasLoadingValue;
    Object loadingValue;
    int extraConfig;
    String name;
  }

  private final Runtime rt;
  boolean tracking;
  boolean stale;
  Owner context;
  private Object laneRoot;
  boolean spectating;
  boolean unflushedStaged;
  private final List<Node> promotedWrites = new ArrayList<>();
  /** Solid's `verdict`: the read while isPending or latest is open. Null otherwise. */
  java.util.function.BiFunction<Node, Node, Object> verdict;
  int disposalDepth;
  boolean inEffectCallback;
  /** Set by effect.ts. */
  java.util.function.Consumer<Node> effectStatusNotify;

  Core(Runtime rt) {
    this.rt = rt;
  }

  private Scheduler s() {
    return rt.scheduler;
  }

  /** GlobalQueue._update. */
  void update(Node el) {
    Scheduler q = s();
    if (el.type == EFFECT_TRACKED) {
      q.dirtyQueue.deleteFromHeap(el);
      el.modified = true;
      Runnable run = el.run;
      q.enqueue(EFFECT_USER, type -> run.run());
    } else if ((el.flags & REACTIVE_ZOMBIE) != 0 && (el.flags & REACTIVE_LANE_DIRTY) == 0) {
      q.deferZombie(el);
    } else if (q.laneStageHook != null && (el.flags & REACTIVE_ZOMBIE) != 0 && laneFrameMember(el)) {
      q.dirtyQueue.deleteFromHeap(el);
      el.flags &= ~(REACTIVE_DIRTY | REACTIVE_CHECK | REACTIVE_LANE_DIRTY);
    } else if (!(q.laneAdoptHook != null && el.x != null && el.x.parked != null && q.laneAdoptHook.adopt(el, 1))) {
      // A reader the landing re-derives whose frame flight the seam parked adopts it at its turn (R5, F-9).
      recompute(el, false);
    }
  }

  private boolean laneFrameMember(Node el) {
    Owner o = el.parent;
    while ((o.flags & REACTIVE_ZOMBIE) != 0) {
      o = o.parent;
    }
    return (o.config & (CONFIG_OVERRIDE | CONFIG_GUESS)) == CONFIG_OVERRIDE
      || (o instanceof Node && ((Node) o).type != 0 && o.x != null && o.x.transaction != null && o.x.transaction.lane);
  }

  void assertNotInEffectCallback() {
    if (inEffectCallback && context == null) {
      throw new IllegalStateException(PRIMITIVE_IN_EFFECT_CALLBACK_MESSAGE);
    }
  }

  private static boolean truthy(Object o) {
    return o != null && !Boolean.FALSE.equals(o);
  }

  void recompute(Node el, boolean create) {
    Scheduler q = s();
    q.bumpNotifyEpoch();
    int isEffect = el.type;
    List<Node> released = null;
    Object superseded = NOT_PENDING;
    Transaction prevLane = q.passLane;
    Object prevMount = laneRoot;
    Object mount = null;
    if (q.laneStageHook != null) {
      laneRoot = create ? (prevLane != null ? prevLane : prevMount) : null;
      mount = laneRoot;
    }
    // R5: the seam's re-derive runs with the flight it parked still current; a later pass asks its own question, the
    // hold's if the hold waits on it; so does a pass of a lane's derivation a frame's write dirtied (Verdict.reask).
    if (q.laneAdoptHook != null && !create && el.x != null) {
      Object p = el.x.parked;
      boolean visit;
      if (p != null) {
        visit = p != el.x.inFlight;
        if (visit) {
          el.x.parked = null;
        }
      } else {
        visit = (el.config & CONFIG_OVERRIDE) != 0 && (el.flags & REACTIVE_LANE_DIRTY) == 0;
      }
      if (visit) {
        q.laneAdoptHook.adopt(el, 2);
      }
    }
    if (q.laneStageHook != null) {
      // The creator's flags on a first pass (0 with no creator running).
      Node creator = create ? creatorPass(context) : null;
      int cf = creator != null ? creator.flags : 0;
      // S-46 (D-25): a first pass under a pass that probed is the mount a display-ahead read gates; so is one its
      // first pass creates: a boundary inside the mount is the mount (S-58).
      // #4806: a render effect reading a verdict memo opens the mount the memo hands it (Show's function child).
      if ((cf & REACTIVE_PROBED) != 0 || (creator != null && (((creator.config & CONFIG_MOUNT_AHEAD) != 0
        && (creator.statusFlags & STATUS_UNINITIALIZED) != 0)
        || (creator.type == EFFECT_RENDER && creator.depsTail != null
          && hasDep(creator, d -> (d.config & CONFIG_VERDICT) != 0, creator.depsTail))))) {
        el.config |= CONFIG_MOUNT_AHEAD;
      }
      Transaction next = null;
      if (((el.flags & REACTIVE_LANE_DIRTY) != 0 || (el.config & (CONFIG_OVERRIDE | CONFIG_GUESS)) == CONFIG_OVERRIDE)
        && el.x != null && el.x.transaction != null && el.x.transaction.lane) {
        next = el.x.transaction;
      } else if (prevLane != null && prevLane.parent.verdict != prevLane && (cf & REACTIVE_RECOMPUTING_DEPS) != 0) {
        next = prevLane;
      }
      q.passLane = next;
    }
    boolean replaced = (el.config & CONFIG_STAGED_ERROR) != 0;
    boolean linked = false;
    if (!create) {
      q.dirtyQueue.deleteFromHeap(el);
      if (q.laneStageHook != null && isEffect == 0 && ((el.statusFlags & STATUS_PENDING) != 0
        || (el.config & (CONFIG_ASYNC | CONFIG_OWN_PROBE | CONFIG_HELD)) == (CONFIG_ASYNC | CONFIG_HELD))) {
        el.config &= ~CONFIG_VERDICT;
      }
      if (el.x != null) {
        el.x.inFlight = null;
        rt.async.releaseFlightTeardown(el);
      }
      if ((el.config & CONFIG_HELD) != 0) {
        Transaction tx = q.txOf(el);
        if (tx.lane || (el.config & CONFIG_LAGS) != 0) {
          // a lane's or a lagging source's own pass stays where it is
        } else if ((el.config & (CONFIG_VERDICT | (EFFECT_RENDER << 23))) == 0
          || (q.observeFlightHook != null && (el.config & (EFFECT_RENDER << 23)) == 0 && bornInto(el, tx))) {
          q.joinPassTx(tx, q.freshHook != null && truthy(q.freshHook.fresh(el, (el.statusFlags & STATUS_UNINITIALIZED) != 0)));
        } else if (tx != q.flushTransaction && (el.statusFlags & STATUS_UNINITIALIZED) == 0
          && (el.config & CONFIG_HELD_FRAME) == 0) {
          if ((superseded = el.pendingValue) != NOT_PENDING) {
            q.insertSubs(el);
          }
          el.pendingValue = NOT_PENDING;
          el.config &= ~CONFIG_HELD;
        }
      }
      if (isEffect == EFFECT_TRACKED || (el.config & CONFIG_STAGED) != 0) {
        List<Node> prev = rt.graph.deferredReleases;
        released = new ArrayList<>();
        rt.graph.deferredReleases = released;
        rt.owners.disposeChildren(el, false, false);
        rt.graph.deferredReleases = prev;
      } else if (el.firstChild != null || el.disposal != null) {
        parkChildren(el);
      }
      // A held staged error stays the newest answer latest shows while this pass's flight is up (D-22, D-41).
      // linked: whether the pass had sources (a first pass did not: it asks no question its committed value answers).
      if (q.passHook != null) {
        linked = el.deps != null;
        if (el.x != null && ((el.config & CONFIG_STAGED_ERROR) != 0 || el.x.aheadError != null)) {
          q.passHook.pass(el, false);
        }
      }
      if ((el.config & CONFIG_STAGED_ERROR) != 0) {
        el.pendingValue = NOT_PENDING;
        el.config ^= CONFIG_STAGED_ERROR;
      }
    }
    int wasUninitialized = el.statusFlags & STATUS_UNINITIALIZED;
    Throwable outgoingError = (el.statusFlags & STATUS_ERROR) != 0 && el.x != null ? el.x.error : null;
    boolean wasPending = (el.statusFlags & STATUS_PENDING) != 0;
    Set<Node> outgoingPendingSources = wasPending && el.x != null ? el.x.pendingSources : null;
    if (outgoingPendingSources != null) {
      outgoingPendingSources = new java.util.LinkedHashSet<>(outgoingPendingSources);
    }
    boolean wasPendingSource = el.x != null && el.x.pendingSources != null && el.x.pendingSources.contains(el);
    boolean stagedErr = false;
    boolean reask = (el.flags & REACTIVE_REASK) != 0
      && !(((el.statusFlags & STATUS_PENDING) != 0 || (el.pendingValue != NOT_PENDING
        // A held user write is not an answer: the refresh over it asks the same question (D-34, #4887, #4888).
        && (el.flags & REACTIVE_MANUAL_WRITE) == 0))
        && el.x != null && !el.x.reask);
    Owner oldcontext = context;
    context = el;
    el.depsTail = null;
    el.depGen++;
    int releaseAfter = el.flags & REACTIVE_RELEASE_AFTER;
    el.flags = REACTIVE_RECOMPUTING_DEPS | (el.flags & (REACTIVE_ZOMBIE | REACTIVE_REASK));
    el.time = q.clock;
    // The pass's previous value: its staging (a lane node's is its lane's), else the committed one.
    Object value = el.pendingValue != NOT_PENDING ? el.pendingValue : el.value;
    int oldHeight = el.height;
    boolean missedWake = false;
    boolean joined = false;
    boolean prevTracking = tracking;
    tracking = true;
    boolean isStaleEffect = isEffect != 0 && isEffect != EFFECT_USER;
    boolean prevStale = stale;
    if (isStaleEffect) {
      stale = true;
    }
    try {
      Object prevInFlight = el.x != null ? el.x.inFlight : null;
      Object fnResult = el.fn.apply(value);
      boolean isAsyncResult = Async.isAsync(fnResult);
      boolean selfRegistered = (el.x != null ? el.x.inFlight : null) != prevInFlight;
      value = selfRegistered || !isAsyncResult ? fnResult : rt.async.handleAsync(el, fnResult, null, null);
      if (!selfRegistered && !isAsyncResult) {
        if (el.x != null) {
          el.x.inFlight = null;
          if (q.holdWorkHook != null) {
            el.config &= ~CONFIG_ASYNC;
          }
        }
        el.loading = false;
      }
      // Lane work this pass served the committed value of a flight still in the air keeps the pending it had: a
      // boundary waiting on it keeps its fallback (F-4, #4862).
      if ((el.statusFlags != 0 || el.x != null)
        && !(q.laneServedHook != null && (el.statusFlags & STATUS_PENDING) != 0 && q.laneServedHook.served(el, null, true))) {
        rt.async.clearStatus(el, create);
      }
    } catch (VirtualMachineError e) {
      throw e;
    } catch (Throwable e) {
      boolean notReady = e instanceof NotReadyError;
      if (q.holdWorkHook != null && (!notReady || el.loading)) {
        el.config &= ~CONFIG_ASYNC;
      }
      if (notReady && el.loading) {
        rt.async.parkLoadingWindow(el, (NotReadyError) e);
      } else {
        if (notReady || !(stagedErr = rt.async.stageError(el, e, true))) {
          if (notReady) {
            ext(el).blocked = true;
          }
          rt.async.notifyStatus(el, notReady ? STATUS_PENDING : STATUS_ERROR, e);
          if (notReady && wasPendingSource && (el.x == null || el.x.inFlight == null)) {
            rt.async.settlePendingSource(el, el);
          }
        }
        if ((notReady || stagedErr) && outgoingPendingSources != null) {
          for (Node source : outgoingPendingSources) {
            if (source != el && !(el.x != null && el.x.pendingSources != null && el.x.pendingSources.contains(source)
              && ((source.statusFlags & STATUS_PENDING) != 0 || rt.async.retryReaches(el, source)))) {
              rt.async.settlePendingSource(el, source);
            }
          }
        }
      }
    } finally {
      tracking = prevTracking;
      if (q.laneStageHook != null) {
        laneRoot = prevMount;
      }
      if (isStaleEffect) {
        stale = prevStale;
      }
      missedWake = (el.flags & REACTIVE_MISSED_WAKE) != 0;
      int joinMask = mount != null
        ? (prevLane != null || isEffect != 0 || (el.statusFlags & STATUS_PENDING) == 0
          ? REACTIVE_JOINED | REACTIVE_STAGED_READ : 0)
        : REACTIVE_JOINED;
      joined = (el.flags & joinMask) != 0;
      if (q.observeFlightHook != null) {
        el.config = (el.config & ~(CONFIG_VERDICT | CONFIG_OWN_PROBE | CONFIG_AHEAD)) | (el.flags & REACTIVE_PROBED)
          | ((el.flags & REACTIVE_WINDOW) << 9) | ((el.flags & REACTIVE_AHEAD) << 11);
      }
      el.flags = el.flags & (REACTIVE_ZOMBIE | REACTIVE_DISPOSED | REACTIVE_FRAME_READ | REACTIVE_STAGED_READ
        | REACTIVE_LANE_READ | REACTIVE_SCREEN_READ | REACTIVE_PROBE_UNANSWERED);
      context = oldcontext;
      if (released != null) {
        for (Node node : released) {
          rt.async.releaseIfSettledUnobserved(node);
        }
      }
      // A pass that read only committed values asks the committed question again (A24, A19 exc. 2): a re-ask too.
      if (linked && !reask && (el.statusFlags & STATUS_PENDING) != 0) {
        reask = q.passHook.pass(el, true);
      }
      if (el.x != null) {
        el.x.reask = reask && (el.statusFlags & STATUS_PENDING) != 0;
      }
    }
    if ((el.flags & REACTIVE_DISPOSED) != 0) {
      rt.graph.clearDeps(el);
      rt.async.clearInFlight(el);
      if (q.laneStageHook != null) {
        q.passLane = prevLane;
      }
      return;
    }
    Transaction lane = q.laneStageHook == null ? null : q.passLane;
    boolean errored = (el.x != null && el.x.error != null) || stagedErr;
    if (q.laneStageHook != null && lane != null) {
      if (q.laneStageHook.stage(el, lane, create, errored)) {
        q.passLane = lane;
      } else {
        lane = null;
      }
    }
    // The transaction this flush (or tick) has joined, if any.
    Transaction tx = q.flushTransaction != null ? q.flushTransaction : q.passTx;
    if (!errored) {
      boolean unstaged = el.pendingValue == NOT_PENDING;
      Object compareValue = !unstaged ? el.pendingValue : el.value;
      // A recovery to the last good value in a flush that has joined a hold is a change of answer (D-41, S-53).
      boolean valueChanged = (unstaged && wasUninitialized != 0 && isEffect == 0)
        || (el.x != null && el.x.shownError != null) || (outgoingError != null && tx != null) || replaced
        // Lane work on a node a held pass created has no screen: the lane's value is a change (#3835, F-11).
        || (lane != null && el.parent instanceof Node && (el.parent.config & CONFIG_HELD) != 0)
        || !isSame(el, compareValue, value);
      if (isEffect != 0 && valueChanged
        && !((el.flags & REACTIVE_SCREEN_READ) != 0 && !el.modified && ValueEquality.same(el.prevValue, value))
        && unstaged) {
        el.modified = el.x == null || el.x.error == null;
        if (!create) {
          if (el.boundRunEffect == null) {
            el.boundRunEffect = type -> rt.effects.runEffect(el, type);
          }
          q.enqueue(isEffect, el.boundRunEffect, lane);
        }
      }
      if (q.laneOutcomeHook != null && !create && lane == null && (el.config & CONFIG_GUESS) != 0
        && q.laneOutcomeHook.outcome(el, value, errored)) {
        // the lane decided
      } else if (valueChanged) {
        if (lane != null) {
          // Lane work: the lane's staging, revealed at the next seam.
          if (isEffect != 0 && el.pendingValue == NOT_PENDING) {
            el.value = value;
          } else {
            el.pendingValue = value;
          }
          // Born in the lane: no committed value until the lane lands (its correction re-derives it on the truth).
          // Not an effect: its value slot is private and its first run is the lane's (#4871).
          if (create && isEffect == 0) {
            el.statusFlags |= STATUS_UNINITIALIZED;
          }
        } else if (create
          ? !(tx != null && (joined || creatorJoined(oldcontext)))
          : isEffect != 0 && el.pendingValue == NOT_PENDING) {
          el.value = value;
        } else {
          el.pendingValue = value;
          if (outgoingError != null) {
            el.x.shownError = outgoingError;
          }
          if (create) {
            q.holdNode(el, tx);
            el.statusFlags |= STATUS_UNINITIALIZED;
            if (q.freshHook != null) {
              q.freshHook.fresh(el, mount == null ? q.flushTransaction : null);
            }
          }
        }
        // Lane work re-staged: the lane's members re-derive as its work (laneDirty notifies them first).
        if (el.subs != null) {
          if (lane != null) {
            q.laneDirty(el, lane);
          } else {
            q.insertSubs(el);
          }
        }
      } else if (el.height != oldHeight) {
        for (Link l = el.subs; l != null; l = l.nextSub) {
          q.dirtyQueue.insertIntoHeapHeight(l.sub);
        }
      }
      if (!valueChanged && (el.x == null || el.x.error == null)) {
        if (outgoingError != null) {
          rt.async.settleErroredDependents(el, outgoingError);
        }
        if (outgoingPendingSources != null) {
          for (Node source : outgoingPendingSources) {
            if (source != el) {
              rt.async.settlePendingSource(el, source);
            }
          }
        }
      }
      if (wasPendingSource && (el.statusFlags & (STATUS_PENDING | STATUS_UNINITIALIZED)) == 0) {
        rt.async.settlePendingSource(el, el);
      }
    }
    if (create && lane == null && joined && (el.statusFlags & STATUS_PENDING) != 0) {
      Transaction t = q.flushTransaction != null ? q.flushTransaction : q.passTx;
      if (t != null && !t.lane) {
        boolean rearmed = isEffect != 0 && q.freshHook != null && Integer.valueOf(CAUGHT_REARMED).equals(q.freshHook.fresh(el, null));
        if (!rearmed) {
          q.holdNode(el, t);
        }
      }
    }
    // Lane work's staging is the lane's, revealed at its seam: its tail is judged as an unchanged pass's.
    if ((el.x == null || el.x.error == null) && (lane != null || el.pendingValue == NOT_PENDING)
      && !(isEffect != 0 && el.modified)) {
      if (create || isEffect == EFFECT_TRACKED) {
        rt.graph.trimStaleDeps(el);
      } else {
        q.heldTrim(el);
      }
    }
    if (el.pendingValue != NOT_PENDING
      || (el.x != null && (el.x.pendingFirstChild != null || el.x.pendingDisposal != null))
      || ((el.statusFlags & (STATUS_PENDING | STATUS_UNINITIALIZED)) != 0 && (!create || (el.statusFlags & STATUS_PENDING) != 0))) {
      el.config |= CONFIG_STAGED;
      if (lane == null) {
        q.queuePendingNode(el);
      }
    }
    if (q.laneStageHook != null) {
      q.passLane = prevLane;
    }
    if (missedWake) {
      q.dirtyQueue.enqueueSub(el);
      q.schedule();
    }
    // Re-derived to the staging it superseded (#4417): its held readers keep their pass and children.
    if (q.keepReadersHook != null && superseded != NOT_PENDING && ValueEquality.same(value, superseded)) {
      q.keepReadersHook.accept(el);
    }
    if (releaseAfter != 0) {
      rt.async.releaseIfSettledUnobserved(el);
    }
  }

  private boolean creatorJoined(Owner oldcontext) {
    Node creator = creatorPass(oldcontext);
    return creator != null && (creator.flags & REACTIVE_JOINED) != 0;
  }

  private void updateIfNecessary(Node el) {
    if ((el.flags & (REACTIVE_RECOMPUTING_DEPS | REACTIVE_DISPOSED)) != 0) {
      return;
    }
    if ((el.flags & REACTIVE_CHECK) != 0) {
      for (Link d = el.deps; d != null; d = d.nextDep) {
        Node dep = d.dep;
        if (dep.fn != null) {
          updateIfNecessary(dep);
        }
        if ((el.flags & REACTIVE_DIRTY) != 0) {
          break;
        }
      }
    }
    if ((el.flags & REACTIVE_DIRTY) != 0
      || (el.x != null && el.x.error != null && el.time < s().clock && el.x.inFlight == null)) {
      recompute(el, false);
    }
    el.flags = el.flags & (REACTIVE_IN_HEAP | REACTIVE_IN_HEAP_HEIGHT | REACTIVE_ZOMBIE | REACTIVE_DISPOSED
      | REACTIVE_MANUAL_WRITE | REACTIVE_FRAME_READ | REACTIVE_STAGED_READ | REACTIVE_LANE_READ | REACTIVE_SCREEN_READ
      | REACTIVE_PROBE_UNANSWERED);
  }

  Node computed(Compute fn, NodeOptions options) {
    Node self = new Node(rt);
    boolean loading = options != null && options.hasLoadingValue;
    self.config = (options != null && options.ownedWrite ? CONFIG_OWNED_WRITE : 0)
      | (context == null || (options != null && options.lazy) ? CONFIG_AUTO_DISPOSE : 0)
      | (options != null && options.sync ? CONFIG_SYNC : 0)
      | (options != null ? options.extraConfig : 0);
    self.equals = options != null ? options.equals : Node.IS_EQUAL;
    self.name = options != null ? options.name : null;
    self.fn = fn;
    self.value = loading ? options.loadingValue : null;
    self.parent = context;
    self.flags = options != null && options.lazy ? REACTIVE_LAZY : REACTIVE_NONE;
    self.statusFlags = loading ? 0 : STATUS_UNINITIALIZED;
    self.time = s().clock;
    self.loading = loading;
    if (options != null && options.unobserved != null) {
      ext(self).unobserved = options.unobserved;
    }
    setupComputedNode(self, options != null && options.lazy);
    return self;
  }

  NodeExtension ext(Owner el) {
    if (el.x == null) {
      el.x = new NodeExtension();
    }
    return el.x;
  }

  /**
   * #4777: the pass whose plain read made this flush adopt a hold (it had no transaction before): a window that pass
   * then opens can give the hold back and start over (Verdict.markVerdictReader).
   */
  Node adopter;

  void joinPass(Node c, Node el) {
    Scheduler q = s();
    if (q.observeFlightHook != null && q.flushTransaction == null) {
      adopter = c;
      q.adopted.clear();
    }
    c.flags |= REACTIVE_JOINED;
    if ((el.statusFlags & STATUS_UNINITIALIZED) != 0 || c.type != EFFECT_RENDER) {
      q.joinPassTx(q.txOf(el), (c.type == 0 && (c.statusFlags & STATUS_UNINITIALIZED) != 0)
        || (q.freshHook != null && truthy(q.freshHook.fresh(c, null))));
    }
  }

  void joinPassAt(Node c, Transaction t) {
    Scheduler q = s();
    c.flags |= REACTIVE_JOINED;
    q.joinPassTx(t, (c.type == 0 && (c.statusFlags & STATUS_UNINITIALIZED) != 0)
      || (q.freshHook != null && truthy(q.freshHook.fresh(c, null))));
  }

  private boolean frameRead(Node c, Node el) {
    Scheduler q = s();
    boolean verdictReader = q.observeFlightHook != null && (c.config & CONFIG_VERDICT) != 0;
    boolean lane = q.laneStageHook != null && q.passLane != null;
    // S-46 (D-25): a render effect a probing pass is mounting is not a leaf of the screen: its first pass reading the
    // hold's staging or flight is born held, whatever else it read (S-58). Not lane work reading a held node that is
    // not pending: a lane never makes a flush the hold's (D-37).
    if (q.laneStageHook != null && (c.config & CONFIG_MOUNT_AHEAD) != 0 && (c.statusFlags & STATUS_UNINITIALIZED) != 0
      && (!lane || (el.statusFlags & STATUS_PENDING) != 0)) {
      joinPass(c, el);
      return false;
    }
    // #4544: not a pass whose posture is only inherited, reading the hold's own write: it is the hold's work.
    // Not served the screen, the pass reads the staging and joins el's transaction, but for the lane case below.
    if (!(verdictReader && q.holdStagingHook.test(c, el))
      && !((!lane || ((c.statusFlags & STATUS_UNINITIALIZED) != 0 && (el.statusFlags & STATUS_PENDING) != 0))
        && !verdictReader && ((c.config & (EFFECT_RENDER << 23)) == 0 || (el.config & CONFIG_INPUTS_PUBLISHED) != 0
          // S-46 (D-25): a render effect a probing pass is mounting is born held, not a leaf of the screen.
))) {
      Transaction t = q.txOf(el);
      // A lane re-based over this transaction's answer reads that staging as the lane's render effects do,
      // joining nothing: lane work never makes a flush the hold's (D-37, #4643).
      if (lane && q.passLane.over != null && Scheduler.resolveTx(q.passLane.over) == t && !verdictReader) {
        return false;
      }
      if (!((!lane && t == q.flushTransaction && !verdictReader) || bornInto(c, t))) {
        q.staleReader(c, t);
        if (lane || verdictReader) {
          q.laneServedHook.served(c, el, false);
        }
        return true;
      }
    }
    joinPass(c, el);
    return false;
  }

  /** A dep of c that f picks: this pass's reads, then its last pass's tail; this pass's reads only with tail. */
  private static boolean hasDep(Node c, java.util.function.Predicate<Node> f, Link tail) {
    for (Link d = c.deps; d != null; d = d == tail ? null : d.nextDep) {
      if (f.test(d.dep)) {
        return true;
      }
    }
    return false;
  }

  /**
   * #4806 (S-46, D-25): a staging a verdict pass reads for the first time (not on its last pass, not yet on this one)
   * is content the pass opens, not a value it keeps (stagedScreen).
   */
  private boolean fresh;

  private static boolean readsFresh(Node c, Node el) {
    return el.pendingValue != NOT_PENDING && (c.config & CONFIG_VERDICT) != 0 && !hasDep(c, d -> d == el, null);
  }

  boolean bornInto(Node c, Transaction t) {
    return ((c.statusFlags & STATUS_UNINITIALIZED) != 0 || (c.config & CONFIG_HELD_FRAME) != 0)
      && (c.config & CONFIG_HELD) != 0 && s().txOf(c) == t;
  }

  Node creatorPass(Owner owner) {
    if (owner != null && owner.root) {
      return owner.parentComputed;
    }
    return owner instanceof Node ? (Node) owner : null;
  }

  int creatorReads(Node p, int born) {
    p = creatorPass(p.parent);
    return p != null && (p.flags & REACTIVE_RECOMPUTING_DEPS) != 0
      ? creatorReads(p, born | p.flags)
      : born & (REACTIVE_JOINED | REACTIVE_STAGED_READ);
  }

  private void parkChildren(Node el) {
    rt.owners.markDisposal(el);
    NodeExtension x = ext(el);
    x.pendingDisposal = el.disposal;
    x.pendingFirstChild = el.firstChild;
    el.disposal = null;
    el.firstChild = null;
  }

  Node createEffectNode(Compute fn, Node.EffectFn effectFn, Node.ErrorFn errorFn, int type, NodeOptions options) {
    Node self = new Node(rt);
    self.config = (type << 23) | (options != null && options.ownedWrite ? CONFIG_OWNED_WRITE : 0)
      | (options != null && options.sync ? CONFIG_SYNC : 0) | (options != null ? options.extraConfig : 0);
    self.equals = null;
    self.name = options != null ? options.name : null;
    self.fn = fn;
    self.parent = context;
    self.flags = REACTIVE_LAZY;
    self.statusFlags = STATUS_UNINITIALIZED;
    self.time = s().clock;
    self.effectFn = effectFn;
    self.errorFn = errorFn;
    self.type = type;
    if (options != null && options.unobserved != null) {
      ext(self).unobserved = options.unobserved;
    }
    setupComputedNode(self, true);
    return self;
  }

  private void setupComputedNode(Node self, boolean lazy) {
    self.prevHeap = self;
    Node parent = context != null && context.root ? context.parentComputed : context instanceof Node ? (Node) context : null;
    if (context != null && (context.config & CONFIG_CHILDREN_FORBIDDEN) != 0) {
      throw new IllegalStateException(PRIMITIVE_IN_FORBIDDEN_SCOPE_MESSAGE);
    }
    assertNotInEffectCallback();
    if (context != null) {
      rt.owners.linkChild(context, self);
    }
    if (parent != null) {
      self.height = parent.height + 1;
    }
    if (!lazy) {
      recompute(self, true);
    }
  }

  Node signal(Object v, NodeOptions options) {
    Node n = new Node(rt);
    n.equals = options != null ? options.equals : Node.IS_EQUAL;
    n.name = options != null ? options.name : null;
    n.config = options != null && options.ownedWrite ? CONFIG_OWNED_WRITE : 0;
    n.value = v;
    n.time = s().clock;
    if (options != null && options.unobserved != null) {
      ext(n).unobserved = options.unobserved;
    }
    return n;
  }

  /**
   * A store slot node (CONFIG_SLOT_NODE): the target and key as back-refs in place of closures, and the store's
   * wrap cache and accessor verdict pre-shaped. `ownedWrite` is baked in: the setter carries the owned-scope
   * guard, and node-level writes are the store's notification machinery.
   */
  Node slotSignal(Object v, java.util.function.BiPredicate<Object, Object> equals, Node.Host host, Object key, boolean acc) {
    Node n = new Node(rt);
    n.equals = equals;
    n.config = CONFIG_OWNED_WRITE | CONFIG_SLOT_NODE;
    n.value = v;
    n.time = s().clock;
    n.host = host;
    n.key = key;
    n.acc = acc;
    return n;
  }

  <T> T untrack(Supplier<T> fn) {
    boolean prevTracking = tracking;
    tracking = false;
    try {
      return fn.get();
    } finally {
      tracking = prevTracking;
    }
  }

  <T> T spectate(Supplier<T> fn) {
    boolean prev = spectating;
    spectating = true;
    try {
      return untrack(fn);
    } finally {
      spectating = prev;
    }
  }

  void prepareComputed(Node comp, boolean refresh) {
    if ((comp.flags & REACTIVE_LAZY) != 0) {
      comp.flags &= ~REACTIVE_LAZY;
      recompute(comp, true);
    } else if ((comp.flags & REACTIVE_DISPOSED) != 0) {
      if ((comp.config & CONFIG_AUTO_DISPOSE) != 0) {
        Owner parent = comp.parent;
        if (parent != null) {
          if ((parent.flags & REACTIVE_DISPOSED) != 0) {
            comp.config &= ~CONFIG_AUTO_DISPOSE;
            return;
          }
          if ((comp.flags & REACTIVE_ZOMBIE) == 0) {
            rt.owners.linkChild(parent, comp);
          }
        }
        recompute(comp, true);
      }
    } else if (refresh) {
      updateIfNecessary(comp);
    }
  }

  /**
   * A staging equal to the committed value is writes that netted (D-8). Solid asks with `===`; here a value
   * compares by ValueEquality, equals and all its state, and a store's slot by identity: it holds backings and
   * rows, which are told apart by identity, and two loads of one row are not the same value.
   */
  boolean nets(Node el) {
    return el.pendingValue == el.value
      || ((el.config & CONFIG_SLOT_NODE) == 0 && ValueEquality.same(el.pendingValue, el.value));
  }

  boolean readerSeesCommitted(Node el, Node c) {
    return c == null || el.pendingValue == NOT_PENDING || (c.config & CONFIG_CHILDREN_FORBIDDEN) != 0;
  }

  void markUnflushedStaged() {
    unflushedStaged = true;
  }

  Object unflushedValue(Node el) {
    if (s().running || el.pendingValue == NOT_PENDING || (el.config & CONFIG_PROMOTED) != 0) {
      return NOT_PENDING;
    }
    if ((el.config & CONFIG_HELD) != 0) {
      return el.x.flushedAt == s().clock ? el.x.flushed : NOT_PENDING;
    }
    return el.value;
  }

  void stashFlushed(Node el) {
    NodeExtension x = el.x;
    if (x.flushedAt != s().clock) {
      // D-8: the flush checks whether the rewrite nets (Verdict.revert), once per node per flush.
      if (s().revertHook != null) {
        s().heldRewrites.add(el);
      }
      x.flushed = el.pendingValue;
      x.flushedAt = s().clock;
      unflushedStaged = true;
    }
  }

  /** The value a signal had when this tick began writing it: the flushed staging of a held slot, else committed. */
  Object tickBase(Node el) {
    return (el.config & CONFIG_HELD) != 0 && el.x != null && el.x.flushedAt == s().clock ? el.x.flushed : el.value;
  }

  boolean markLateLinker(Node c) {
    c.flags |= REACTIVE_MISSED_WAKE;
    return true;
  }

  void resyncUnflushedCompanions() {
    unflushedStaged = false;
    if (!promotedWrites.isEmpty()) {
      for (Node el : promotedWrites) {
        el.config &= ~CONFIG_PROMOTED;
      }
      promotedWrites.clear();
    }
  }

  void pullComputed(Node owner, Node c) {
    Heap heap = s().dirtyQueue;
    if (owner.height >= heap.min || (owner.flags & REACTIVE_CHECK) != 0) {
      heap.markNode(c, REACTIVE_DIRTY);
      heap.markHeap();
      updateIfNecessary(owner);
    } else if ((c.config & CONFIG_FRESH_READ) != 0) {
      updateIfNecessary(owner);
    }
    int height = owner.height;
    if (owner.parent == c) {
      owner.flags |= REACTIVE_OWNER_READS;
    } else if (height >= c.height) {
      c.height = height + 1;
      heap.liftOwned(c, c.height);
    }
  }

  private boolean servesStaged(Node c, Node el, Node owner) {
    Scheduler q = s();
    if (q.passLane != null || (c.statusFlags & owner.statusFlags & STATUS_UNINITIALIZED) == 0
      || el.pendingValue == NOT_PENDING || (el.config & (CONFIG_HELD | CONFIG_STAGED_ERROR)) != 0 || c.type != 0) {
      return false;
    }
    if ((c.flags & REACTIVE_MISSED_WAKE) != 0) {
      return true;
    }
    if (c.pendingValue == NOT_PENDING && (c.x == null || c.x.served != q.clock)
      && ((c.statusFlags & STATUS_PENDING) == 0 || (c.x != null && c.x.pendingSources != null
        && c.x.pendingSources.remove(((NotReadyError) owner.x.error).source)))) {
      ext(c).served = q.clock;
      c.flags |= REACTIVE_MISSED_WAKE;
      return true;
    }
    return false;
  }

  /** Solid's read(). */
  Object read(Node el) {
    Scheduler q = s();
    Owner ctx = context;
    Node c = ctx != null && ctx.root ? ctx.parentComputed : ctx instanceof Node ? (Node) ctx : null;
    if (verdict != null) {
      return verdict.apply(el, c);
    }
    if (el.fn != null) {
      prepareComputed(el, false);
    }
    if (el.fn == null && (!unflushedStaged || el.pendingValue == NOT_PENDING) && (el.config & CONFIG_OVERRIDE) == 0) {
      if (c != null) {
        // (Untracked reads count as fresh never: no dep to compare.)
        if (q.laneStageHook != null) {
          fresh = tracking && readsFresh(c, el);
        }
        if (tracking) {
          rt.graph.link(el, c);
        }
        if ((el.config & CONFIG_HELD) != 0 && (c.config & CONFIG_CHILDREN_FORBIDDEN) == 0) {
          if (frameRead(c, el)) {
            return el.value;
          }
        }
      }
      if (c == null || el.pendingValue == NOT_PENDING || (c.config & CONFIG_CHILDREN_FORBIDDEN) != 0) {
        return el.value;
      }
      boolean netted = nets(el);
      if (netted || (((q.observeFlightHook != null && (c.config & CONFIG_VERDICT) != 0)
        || (q.laneStageHook != null && q.passLane != null && q.passLane.folded != null)) && stagedScreen(c, el))) {
        return el.value;
      }
      stagedRead(c, null);
      return el.pendingValue;
    }
    boolean committed = false;
    // A re-read: link reused the link this pass's last pass made to el. Only a re-read retries an errored source.
    boolean reread = false;
    if (c != null) {
      if (q.laneStageHook != null) {
        fresh = tracking && readsFresh(c, el);
      }
      if (tracking) {
        reread = rt.graph.link(el, c);
        if (el.fn != null) {
          pullComputed(el, c);
          if (q.observeFlightHook != null && ((c.statusFlags & STATUS_UNINITIALIZED) != 0
            ? (c.config & CONFIG_HELD) != 0 || q.flushTransaction != null
            : (c.config & CONFIG_HELD_FRAME) != 0)) {
            // #4544 (F-6): a render effect never committed reading a settled verdict reader's value reads ahead.
            if (c.type == EFFECT_RENDER && (el.config & CONFIG_VERDICT) != 0
              && (el.statusFlags & (STATUS_PENDING | STATUS_UNINITIALIZED)) == 0) {
              c.flags |= REACTIVE_AHEAD;
            }
            // #4776, #4778 (D-25): a sync verdict memo is display while only the display reads it. A pass of a hold's
            // own work reading it makes it that hold's: it re-derives now, served the hold's writes, and the reader
            // reads that. A memo that probes in its own body stays the screen's for a held reader (F-6).
            // A pass that asks is display like any other (S-51): an async derivation's read seats nothing; re-derived
            // into the hold, the memo pulled the branch it gates into the verdict lane, born there, and the lane
            // waited on that branch's mount while the mount waited on the lane (#4965).
            if ((el.config & (CONFIG_VERDICT | CONFIG_FRAME | CONFIG_ASYNC | CONFIG_OWN_PROBE)) == CONFIG_VERDICT
              && (c.config & CONFIG_ASYNC) == 0) {
              Transaction held = (c.config & CONFIG_HELD) != 0 ? q.txOf(c) : q.flushTransaction;
              Transaction t = held != null ? Scheduler.resolveTx(held) : null;
              NodeExtension x = ext(el);
              if (x.readIn != t) {
                x.readIn = t;
                recompute(el, false);
              }
            }
          }
          if (q.observeFlightHook != null && c.type == 0) {
            c.flags |= el.config & CONFIG_VERDICT & ((el.statusFlags & STATUS_PENDING) != 0
              && ((c.config & CONFIG_STAGED) != 0 || (c.statusFlags & STATUS_UNINITIALIZED) != 0) ? c.config : -1);
          }
        }
      }
      if ((el.config & CONFIG_HELD) != 0 && (el.config & CONFIG_OVERRIDE) == 0
        && (c.config & CONFIG_CHILDREN_FORBIDDEN) == 0) {
        if ((el.statusFlags & STATUS_UNINITIALIZED) != 0) {
          joinPass(c, el);
        } else {
          committed = frameRead(c, el);
        }
      }
    }
    if (q.laneReadHook != null && (el.config & CONFIG_OVERRIDE) != 0) {
      Object v = q.laneReadHook.read(c, el);
      if (v != NOT_PENDING) {
        return v;
      }
    }
    if (q.laneStageHook != null && (el.statusFlags & STATUS_PENDING) != 0 && !committed
      && (el.config & CONFIG_OVERRIDE) == 0 && (el.statusFlags & STATUS_UNINITIALIZED) == 0) {
      // A verdict reader first, in a lane or not: a memo's plain read of a flight observes it (A10, #4661).
      // A mount a probing pass opened observes the flight on its first pass whatever it read ahead (S-46, S-58).
      if (c != null && (c.config & CONFIG_VERDICT) != 0
        && !((c.config & CONFIG_MOUNT_AHEAD) != 0 && (c.statusFlags & STATUS_UNINITIALIZED) != 0)) {
        committed = q.observeFlightHook.test(c, el);
      } else if (q.passLane != null && (!(c != null && (c.statusFlags & STATUS_UNINITIALIZED) != 0)
        || bornOfLaneRerun(c))) {
        // Lane work: served the committed value, unless it read a staging of the flush this pass (F-2; S-57).
        committed = q.laneServedHook.served(c, el, true);
      }
    }
    if ((el.statusFlags & STATUS_PENDING) != 0 && !committed) {
      if (c != null) {
        if ((c.config & CONFIG_CHILDREN_FORBIDDEN) == 0 || (el.statusFlags & STATUS_UNINITIALIZED) != 0) {
          if (q.observeFlightHook != null && servesStaged(c, el, el)) {
            return el.pendingValue;
          }
          if (!tracking && !spectating && el != c) {
            rt.graph.link(el, c);
          }
          throw Errors.<RuntimeException>sneak(el.x.error);
        }
      } else if ((el.statusFlags & STATUS_UNINITIALIZED) != 0) {
        throw Errors.<RuntimeException>sneak(el.x.error);
      }
    }
    if (el.fn != null && (el.statusFlags & STATUS_ERROR) != 0) {
      // Not a zombie: its fate is the seam's (L2); its retry livelocked with the live frame's readers (S-58).
      // A reader's first read is no question: a boundary its memo re-creates, or a mount, reads the error and asks
      // nothing (F-9, #5002).
      if (reread && el.time < q.clock && (el.flags & REACTIVE_ZOMBIE) == 0) {
        recompute(el, false);
        return read(el);
      }
      if (!committed && (el.config & CONFIG_STAGED_ERROR) != 0) {
        serve(el, c);
      }
      throw Errors.<RuntimeException>sneak(el.x.error);
    }
    if (committed || c == null) {
      throwShown(el);
    }
    Object value = serve(el, committed ? null : c);
    if (c == null && el.fn != null && (el.config & CONFIG_AUTO_DISPOSE) != 0 && (el.statusFlags & STATUS_PENDING) == 0
      && el.subs == null) {
      rt.graph.dormantNodes.add(el);
      q.schedule();
    }
    return value;
  }

  /**
   * A memo's first pass created by a guess lane's re-run of a memo that has a screen (#4824): it stands where the one
   * it replaces stood, so lane work's read of a parent's flight is the screen's for it too.
   */
  private boolean bornOfLaneRerun(Node c) {
    Owner p = c.parent;
    return !Lanes.isVerdict(s().passLane) && p instanceof Node && ((Node) p).fn != null
      && (((Node) p).statusFlags & STATUS_UNINITIALIZED) == 0 && (p.config & CONFIG_FRAME) == 0;
  }

  private void throwShown(Node el) {
    if (el.x != null && el.x.shownError != null) {
      throw Errors.<RuntimeException>sneak(el.x.shownError);
    }
  }

  Object serve(Node el, Node c) {
    Scheduler q = s();
    if (el.pendingValue != NOT_PENDING && (el.statusFlags & STATUS_UNINITIALIZED) != 0
      && (c == null || spectating || (c.config & CONFIG_CHILDREN_FORBIDDEN) != 0)) {
      throw new NotReadyError(null);
    }
    Object u = c != null && unflushedStaged ? unflushedValue(el) : NOT_PENDING;
    if (u != NOT_PENDING) {
      markLateLinker(c);
      return u;
    }
    if (readerSeesCommitted(el, c)) {
      return el.value;
    }
    if (q.observeFlightHook != null && (c.config & CONFIG_VERDICT) != 0 && (el.statusFlags & STATUS_UNINITIALIZED) == 0
      && stagedScreen(c, el)) {
      throwShown(el);
      return el.value;
    }
    stagedRead(c, el);
    if ((el.config & CONFIG_STAGED_ERROR) != 0 && el.pendingValue instanceof Throwable) {
      throw Errors.<RuntimeException>sneak((Throwable) el.pendingValue);
    }
    return el.pendingValue;
  }

  void stagedRead(Node c, Node el) {
    if (el == null || (el.statusFlags & STATUS_UNINITIALIZED) == 0) {
      // Lane work this pass served the committed value of a flight now reads a staging of the flush: it throws, with
      // or without a transaction to be the flight's stale reader in yet (#4859).
      if (s().passLane != null) {
        s().laneServedHook.served(c, null, false);
      }
      c.flags |= REACTIVE_STAGED_READ;
      Scheduler q = s();
      if (q.laneSeamsHook != null && (q.passLane != null || (c.type != 0 && (c.config & CONFIG_VERDICT) != 0))) {
        q.stagedReaders.add(c);
      }
    }
  }

  boolean stagedScreen(Node c, Node el) {
    Scheduler q = s();
    if (q.flushTransaction == null || bornInto(c, q.flushTransaction)
      || (el != null && (el.config & (CONFIG_HELD | CONFIG_OVERRIDE)) == CONFIG_HELD)
      // #4544: this flush's own write, read by a pass whose posture is only inherited, is the frame's derivation;
      // a store's node-less staging (no el) too.
      || (q.observeFlightHook != null && q.holdStagingHook.test(c, el))) {
      return false;
    }
    // The staging is the frame's read for a pass in the frame's seat, and the seam re-derives the pass once only if
    // the flush parks (D-22, F-10). Lane work sees the screen (D-37).
    // #4806: content a display-ahead gate opens is a mount, whatever its shape: its verdict lane reveals with the landing.
    // #4966 (F-6, D-23): not under a gate that is only the pass's own isPending window: what a verdict gates shows while
    // the question is open, and a read's place after the probe or before it never changes what shows.
    if (q.laneStageHook != null && el != null && fresh && q.passLane != null && c.flags >>> WINDOW_KINDS != 1) {
      q.passLane.opened = true;
    }
    q.staleReader(c, q.flushTransaction);
    return true;
  }

  void notePromotedWrite(Node el) {
    if (s().running || (el.config & CONFIG_PROMOTED) != 0) {
      return;
    }
    el.config |= CONFIG_PROMOTED;
    promotedWrites.add(el);
  }

  boolean isSame(Node el, Object a, Object b) {
    if (el.equals == Node.IS_EQUAL) {
      return ValueEquality.same(a, b);
    }
    try {
      return el.equals != null && el.equals.test(a, b);
    } catch (NotReadyError e) {
      return false;
    } catch (RuntimeException e) {
      rt.async.notifyStatus(el, STATUS_ERROR, e);
      return true;
    }
  }

  /** Solid's setSignal(el, v). */
  /** While set, where each write that changes a value puts its node (Runtime.recordingWrites). */
  java.util.Set<Node> recording;

  Object setSignal(Node el, Object v) {
    return write(el, v, null);
  }

  /** Solid's setSignal(el, prev => next). */
  Object updateSignal(Node el, UnaryOperator<Object> fn) {
    return write(el, null, fn);
  }

  private Object write(Node el, Object v, UnaryOperator<Object> fn) {
    Scheduler q = s();
    if ((el.config & CONFIG_OWNED_WRITE) == 0 && !(context != null && (context.config & CONFIG_CHILDREN_FORBIDDEN) != 0)
      && context != null && disposalDepth == 0) {
      throw new IllegalStateException(REACTIVE_WRITE_IN_OWNED_SCOPE_SIGNAL_MESSAGE);
    }
    Object currentValue = el.pendingValue == NOT_PENDING ? el.value : el.pendingValue;
    if (fn != null) {
      v = fn.apply(currentValue);
    }
    if (q.laneWriteHook != null && (el.config & CONFIG_OVERRIDE) != 0) {
      return q.laneWriteHook.apply(el, v);
    }
    if ((el.config & CONFIG_HELD) != 0) {
      q.joinFuture(q.txOf(el));
    }
    boolean hasCustom = q.observeFlightHook != null;
    boolean custom = hasCustom && el.equals != Node.IS_EQUAL;
    boolean valueChanged = (el.statusFlags & STATUS_UNINITIALIZED) != 0 || (el.x != null && el.x.shownError != null)
      || (hasCustom && !custom ? !ValueEquality.same(currentValue, v) : !isSame(el, currentValue, v));
    if (!valueChanged) {
      return v;
    }
    if (recording != null) {
      recording.add(el);
    }
    boolean wasStaged = el.pendingValue != NOT_PENDING;
    if (!wasStaged) {
      q.queuePendingNode(el);
    } else if ((el.config & CONFIG_HELD) != 0 && !q.running) {
      stashFlushed(el);
    }
    el.pendingValue = custom && wasStaged
      && !((el.statusFlags & STATUS_UNINITIALIZED) != 0 || (el.x != null && el.x.shownError != null))
      && isSame(el, el.value, v) ? el.value : v;
    if (context != null) {
      notePromotedWrite(el);
    }
    if (el.fn != null) {
      el.time = q.clock;
    }
    if (wasStaged && el.notifiedAt == q.notifyEpoch) {
      return v;
    }
    q.insertSubs(el);
    q.schedule();
    return v;
  }

  /** Async.ts's setSignal(el, () => value): a landing, which no owned-scope check applies to. */
  void setSignalFromLanding(Node el, Object value) {
    Owner previous = context;
    context = null;
    try {
      write(el, value, null);
    } finally {
      context = previous;
    }
  }

  /** Not Solid's: what an update's fn gets now, as updateSignal and setMemo would give it. */
  Object updateInput(Node el) {
    if (el.fn != null) {
      Scheduler q = s();
      boolean held = (el.config & CONFIG_HELD) != 0 && (el.flags & REACTIVE_MANUAL_WRITE) == 0
        && q.txOf(el) != q.flushTransaction;
      if (held) {
        return el.value;
      }
    }
    return el.pendingValue == NOT_PENDING ? el.value : el.pendingValue;
  }

  /** Solid's setMemo: a write to a writable derived signal. */
  Object setMemo(Node el, Object v, UnaryOperator<Object> fn) {
    Scheduler q = s();
    boolean held = (el.config & CONFIG_HELD) != 0 && (el.flags & REACTIVE_MANUAL_WRITE) == 0 && q.txOf(el) != q.flushTransaction;
    if (held && fn != null) {
      v = fn.apply(el.value);
      fn = null;
    }
    if ((el.statusFlags & STATUS_ERROR) != 0) {
      el.x.shownError = el.x.error;
      rt.async.notifyStatus(el, STATUS_NONE, null);
    }
    v = write(el, v, fn);
    el.config &= ~CONFIG_STAGED_ERROR;
    if (held) {
      el.flags = (el.flags & ~REACTIVE_CHECK) | REACTIVE_DIRTY;
      q.dirtyQueue.insertIntoHeap(el);
      q.schedule();
    } else if (el.pendingValue != NOT_PENDING) {
      el.flags |= REACTIVE_MANUAL_WRITE;
    }
    return v;
  }

  <T> T runWithOwner(Owner owner, Supplier<T> fn) {
    Owner oldContext = context;
    boolean prevTracking = tracking;
    context = owner;
    tracking = false;
    try {
      return fn.get();
    } finally {
      context = oldContext;
      tracking = prevTracking;
    }
  }

  <T> T staleValues(Supplier<T> fn, boolean set) {
    boolean prevStale = stale;
    stale = set;
    try {
      return fn.get();
    } finally {
      stale = prevStale;
    }
  }

  void markRefresh(Node node) {
    if (context != null && (node.config & CONFIG_OWNED_WRITE) == 0 && (context.config & CONFIG_CHILDREN_FORBIDDEN) == 0
      && disposalDepth == 0) {
      throw new IllegalStateException(REACTIVE_WRITE_IN_OWNED_SCOPE_REFRESH_MESSAGE);
    }
    if (node.fn != null && (node.flags & REACTIVE_DISPOSED) == 0) {
      node.flags = (node.flags & ~REACTIVE_CHECK) | REACTIVE_DIRTY
        | ((node.flags & (REACTIVE_DIRTY | REACTIVE_CHECK | REACTIVE_IN_HEAP)) != 0 ? 0 : REACTIVE_REASK);
      s().dirtyQueue.insertIntoHeap(node);
      s().schedule();
    }
  }
}
