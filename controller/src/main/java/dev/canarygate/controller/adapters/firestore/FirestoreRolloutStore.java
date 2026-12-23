package dev.canarygate.controller.adapters.firestore;

import com.google.api.gax.rpc.ApiException;
import com.google.api.gax.rpc.StatusCode;
import com.google.cloud.firestore.CollectionReference;
import com.google.cloud.firestore.DocumentReference;
import com.google.cloud.firestore.DocumentSnapshot;
import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.Precondition;
import com.google.cloud.firestore.Query;
import com.google.cloud.firestore.QueryDocumentSnapshot;
import com.google.cloud.firestore.WriteBatch;
import dev.canarygate.controller.decision.Decision;
import dev.canarygate.controller.domain.Rollout;
import dev.canarygate.controller.domain.RolloutException;
import dev.canarygate.controller.ports.RolloutStore;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Rollout state in Firestore (design doc 4.2).
 *
 * <pre>
 * rollouts/{id}                      the Rollout, plus "createdAtMs" for ordering
 * rollouts/{id}/decisions/{seq:10d}  one document per evaluation, keyed by the seq it was made at
 * locks/{service}                    exists while a rollout is active for the service
 * </pre>
 *
 * <p>Concurrency: the compare-and-set is optimistic and holds no locks. It reads the rollout,
 * checks {@code seq}, then commits one atomic batch whose update carries an {@code updateTime}
 * precondition on the document it read; if anyone wrote in between, Firestore rejects the whole
 * batch and nothing is written. (Firestore Standard transactions are pessimistic, and many writers
 * racing to upgrade read locks on one document can stall, which is exactly the case duplicate task
 * deliveries create.) Creating a rollout uses {@code create} on the service lock document, so the
 * lock and the rollout appear together or not at all. Slow work (Cloud Run calls, metric reads)
 * never happens inside a write.
 */
public class FirestoreRolloutStore implements RolloutStore {

  private static final String ROLLOUTS = "rollouts";
  private static final String LOCKS = "locks";
  private static final String DECISIONS = "decisions";

  private final Firestore db;
  private final CollectionReference rollouts;
  private final CollectionReference locks;

  public FirestoreRolloutStore(Firestore db) {
    this(db, ROLLOUTS, LOCKS);
  }

  /** Collection names are injectable so integration tests can isolate themselves. */
  public FirestoreRolloutStore(Firestore db, String rolloutsCollection, String locksCollection) {
    this.db = db;
    this.rollouts = db.collection(rolloutsCollection);
    this.locks = db.collection(locksCollection);
  }

  @Override
  public Optional<Rollout> get(String id) {
    DocumentSnapshot snap = await(rollouts.document(id).get());
    return snap.exists() ? Optional.of(Rollout.fromMap(snap.getData())) : Optional.empty();
  }

  @Override
  public void create(Rollout rollout) {
    DocumentReference doc = rollouts.document(rollout.id());
    DocumentReference lock = locks.document(rollout.service());
    WriteBatch batch = db.batch();
    batch.create(lock, Map.of("rolloutId", rollout.id()));
    batch.create(doc, data(rollout));
    try {
      await(batch.commit());
    } catch (StoreFailure e) {
      if (e.code() == StatusCode.Code.ALREADY_EXISTS) {
        // the lock document exists (or, with a duplicate id, the rollout does): nothing was written
        throw new RolloutException.Conflict(
            "service " + rollout.service() + " already has an active rollout");
      }
      throw e;
    }
  }

  @Override
  public boolean compareAndSet(Rollout expected, Rollout next, Decision decision) {
    DocumentReference doc = rollouts.document(expected.id());
    DocumentReference lock = locks.document(next.service());
    DocumentSnapshot stored = await(doc.get());
    if (!stored.exists() || !Long.valueOf(expected.seq()).equals(stored.getLong("seq"))) {
      return false;
    }
    WriteBatch batch = db.batch();
    // rejected by Firestore, with nothing written, if the document changed since it was read
    batch.update(doc, data(next), Precondition.updatedAt(stored.getUpdateTime()));
    if (decision != null) {
      Map<String, Object> d = new LinkedHashMap<>(decision.toMap());
      d.put("seq", expected.seq());
      batch.set(doc.collection(DECISIONS).document(String.format("%010d", expected.seq())), d);
    }
    if (next.state().isTerminal()) {
      DocumentSnapshot held = await(lock.get());
      if (held.exists() && next.id().equals(held.getString("rolloutId"))) {
        batch.delete(lock);
      }
    }
    try {
      await(batch.commit());
      return true;
    } catch (StoreFailure e) {
      if (e.code() == StatusCode.Code.FAILED_PRECONDITION
          || e.code() == StatusCode.Code.ABORTED
          || e.code() == StatusCode.Code.NOT_FOUND) {
        return false; // another writer got there first; nothing was written
      }
      throw e;
    }
  }

  @Override
  public List<Rollout> listActive() {
    return toRollouts(await(rollouts.whereEqualTo("active", true).get()).getDocuments());
  }

  @Override
  public List<Rollout> listRecent(int limit) {
    Query q = rollouts.orderBy("createdAtMs", Query.Direction.DESCENDING).limit(limit);
    return toRollouts(await(q.get()).getDocuments());
  }

  @Override
  public List<Map<String, Object>> listDecisions(String rolloutId) {
    var docs =
        await(rollouts.document(rolloutId).collection(DECISIONS).orderBy("seq").get())
            .getDocuments();
    List<Map<String, Object>> out = new ArrayList<>();
    for (QueryDocumentSnapshot d : docs) {
      out.add(d.getData());
    }
    return out;
  }

  // ---------------------------------------------------------------------------------- helpers

  private static Map<String, Object> data(Rollout r) {
    Map<String, Object> m = new LinkedHashMap<>(r.toMap());
    m.put("createdAtMs", r.createdAt().toEpochMilli());
    return m;
  }

  private static List<Rollout> toRollouts(List<QueryDocumentSnapshot> docs) {
    List<Rollout> out = new ArrayList<>();
    for (QueryDocumentSnapshot d : docs) {
      out.add(Rollout.fromMap(d.getData()));
    }
    return out;
  }

  /** Longest we wait for one Firestore call before reporting it as failed. */
  static final long CALL_TIMEOUT_SECONDS = 30;

  /** Waits for a Firestore call, bounded; a stuck call must not hold a request thread forever. */
  private static <T> T await(com.google.api.core.ApiFuture<T> future) {
    try {
      return future.get(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new StoreFailure("interrupted while waiting for Firestore", null, e);
    } catch (TimeoutException e) {
      future.cancel(true);
      throw new StoreFailure(
          "Firestore call timed out after " + CALL_TIMEOUT_SECONDS + " s", null, e);
    } catch (ExecutionException e) {
      StatusCode.Code code = null;
      for (Throwable t = e; t != null; t = t.getCause()) {
        if (t instanceof ApiException api) {
          code = api.getStatusCode().getCode();
          break;
        }
      }
      throw new StoreFailure("Firestore call failed: " + e.getCause(), code, e);
    }
  }

  /** A Firestore call failed or timed out; the caller should retry later. */
  public static class StoreFailure extends RuntimeException {
    private final StatusCode.Code code;

    StoreFailure(String message, StatusCode.Code code, Throwable cause) {
      super(message, cause);
      this.code = code;
    }

    /** The gRPC status, or null if the call never got one (timeout, interruption). */
    public StatusCode.Code code() {
      return code;
    }
  }
}
