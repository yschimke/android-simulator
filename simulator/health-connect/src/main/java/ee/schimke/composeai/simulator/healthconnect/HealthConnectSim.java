package ee.schimke.composeai.simulator.healthconnect;

import android.app.Application;
import android.health.connect.AggregateRecordsRequest;
import android.health.connect.AggregateRecordsResponse;
import android.health.connect.HealthConnectException;
import android.health.connect.InsertRecordsResponse;
import android.health.connect.ReadRecordsRequest;
import android.health.connect.ReadRecordsRequestUsingFilters;
import android.health.connect.ReadRecordsRequestUsingIds;
import android.health.connect.ReadRecordsResponse;
import android.health.connect.RecordIdFilter;
import android.health.connect.TimeRangeFilter;
import android.health.connect.datatypes.ActiveCaloriesBurnedRecord;
import android.health.connect.datatypes.AggregationType;
import android.health.connect.datatypes.DistanceRecord;
import android.health.connect.datatypes.ExerciseSessionRecord;
import android.health.connect.datatypes.HeartRateRecord;
import android.health.connect.datatypes.Record;
import android.health.connect.datatypes.SleepSessionRecord;
import android.health.connect.datatypes.StepsRecord;
import android.health.connect.datatypes.WeightRecord;
import android.health.connect.datatypes.units.Energy;
import android.health.connect.datatypes.units.Length;
import android.health.connect.datatypes.units.Mass;
import android.os.Handler;
import android.os.Looper;
import android.os.OutcomeReceiver;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Stateful simulation engine for Android Health Connect supporting both Jetpack {@code
 * androidx.health.connect.client.HealthConnectClient} and Android platform {@code
 * android.health.connect.HealthConnectManager} (API 34+).
 *
 * <p>Controlled via the simulator {@code healthConnect} command to seed/clear health records,
 * manage granted permissions, and toggle SDK availability status.
 */
public final class HealthConnectSim {

  public static final int SDK_UNAVAILABLE = 1;
  public static final int SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED = 2;
  public static final int SDK_AVAILABLE = 3;

  public static final String TYPE_STEPS = "StepsRecord";
  public static final String TYPE_HEART_RATE = "HeartRateRecord";
  public static final String TYPE_SLEEP = "SleepSessionRecord";
  public static final String TYPE_WEIGHT = "WeightRecord";
  public static final String TYPE_ACTIVE_CALORIES = "ActiveCaloriesBurnedRecord";
  public static final String TYPE_DISTANCE = "DistanceRecord";
  public static final String TYPE_EXERCISE = "ExerciseSessionRecord";

  static final String DEFAULT_DATA_ORIGIN = "com.android.simulator";

  private static volatile HealthConnectSim active;

  private final Application app;
  private final Executor main;
  private final AtomicLong idSeq = new AtomicLong(0L);
  private final AtomicLong tokenSeq = new AtomicLong(0L);
  private final AtomicLong changeSeq = new AtomicLong(0L);

  private volatile int sdkStatus = SDK_AVAILABLE;
  private final Set<String> grantedPermissions = Collections.synchronizedSet(new LinkedHashSet<>());
  private final Map<String, StoredRecord> recordsById = new LinkedHashMap<>();
  private final List<ChangeEntry> changeLog = new ArrayList<>();
  private final Map<String, ChangeTokenState> changeTokens = new LinkedHashMap<>();

  private HealthConnectSim(Application app, Executor main) {
    this.app = app;
    this.main = main;
    // The launch state's section, now: before Application.onCreate, so the app's first read sees it.
    baseline.apply(this::handle);
  }

  /** This engine's {@code --state} section; a {@code clear} returns to it. */
  private final ee.schimke.composeai.simulator.EngineBaseline baseline =
      ee.schimke.composeai.simulator.EngineBaseline.take("healthConnect");

  public static HealthConnectSim install(Application app) {
    HealthConnectSim existing = active;
    if (existing != null && existing.app == app) {
      return existing;
    }
    Handler handler = new Handler(Looper.getMainLooper());
    HealthConnectSim engine = new HealthConnectSim(app, handler::post);
    active = engine;
    return engine;
  }

  static HealthConnectSim installForTest(Executor main) {
    HealthConnectSim engine = new HealthConnectSim(null, main);
    active = engine;
    return engine;
  }

  public static HealthConnectSim current() {
    return active;
  }

  public static void resetCurrent() {
    active = null;
  }

  public static HealthConnectSim getOrCreate() {
    HealthConnectSim cur = active;
    if (cur != null) return cur;
    HealthConnectSim created = new HealthConnectSim(null, defaultMainExecutor());
    active = created;
    return created;
  }

  private static Executor defaultMainExecutor() {
    try {
      Looper mainLooper = Looper.getMainLooper();
      if (mainLooper != null) {
        Handler h = new Handler(mainLooper);
        return h::post;
      }
    } catch (RuntimeException | LinkageError ignored) {
    }
    return Runnable::run;
  }

  public int getSdkStatus() {
    return sdkStatus;
  }

  public void setSdkStatus(int status) {
    if (status != SDK_UNAVAILABLE
        && status != SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED
        && status != SDK_AVAILABLE) {
      throw new IllegalArgumentException("Unknown Health Connect sdkStatus: " + status);
    }
    this.sdkStatus = status;
  }

  public Set<String> getGrantedPermissions() {
    synchronized (grantedPermissions) {
      return new LinkedHashSet<>(grantedPermissions);
    }
  }

  public void grantPermissions(Collection<String> permissions) {
    if (permissions == null) return;
    synchronized (grantedPermissions) {
      for (String p : permissions) {
        if (p != null && !p.isEmpty()) grantedPermissions.add(p);
      }
    }
  }

  public void revokePermissions(Collection<String> permissions) {
    if (permissions == null) return;
    synchronized (grantedPermissions) {
      for (String p : permissions) {
        if ("*".equals(p)) {
          grantedPermissions.clear();
          return;
        }
        grantedPermissions.remove(p);
      }
    }
  }

  public void revokeAllPermissions() {
    grantedPermissions.clear();
  }

  /** The app has asked Health Connect for something: a client or a platform call. */
  private volatile boolean used;

  /** Whether the app has used Health Connect this session: its control panel's "in use". */
  public boolean inUse() {
    if (used) return true;
    synchronized (recordsById) {
      return !changeTokens.isEmpty();
    }
  }

  public int recordCount() {
    synchronized (recordsById) {
      return recordsById.size();
    }
  }

  public void clear() {
    synchronized (recordsById) {
      recordsById.clear();
      changeLog.clear();
      changeTokens.clear();
    }
    grantedPermissions.clear();
    sdkStatus = SDK_AVAILABLE;
  }

  static String canonicalRecordType(String raw) {
    if (raw == null) return "";
    String trimmed = raw.trim();
    if (trimmed.isEmpty()) return "";
    int dot = trimmed.lastIndexOf('.');
    String simple = dot >= 0 ? trimmed.substring(dot + 1) : trimmed;
    switch (simple.toLowerCase(Locale.ROOT)) {
      case "steps":
      case "stepsrecord":
        return TYPE_STEPS;
      case "heartrate":
      case "heart_rate":
      case "heartraterecord":
        return TYPE_HEART_RATE;
      case "sleep":
      case "sleepsession":
      case "sleep_session":
      case "sleepsessionrecord":
        return TYPE_SLEEP;
      case "weight":
      case "weightrecord":
        return TYPE_WEIGHT;
      case "calories":
      case "activecalories":
      case "active_calories":
      case "activecaloriesburned":
      case "activecaloriesburnedrecord":
        return TYPE_ACTIVE_CALORIES;
      case "distance":
      case "distancerecord":
        return TYPE_DISTANCE;
      case "exercise":
      case "exercisesession":
      case "exercise_session":
      case "exercisesessionrecord":
        return TYPE_EXERCISE;
      default:
        return simple;
    }
  }

  private String nextId() {
    return "hc-" + idSeq.incrementAndGet();
  }

  private StoredRecord upsertStoredRecord(StoredRecord rec) {
    synchronized (recordsById) {
      // If a record with the same clientRecordId and recordType already exists, update its UID.
      if (rec.clientRecordId != null && !rec.clientRecordId.isEmpty()) {
        for (StoredRecord existing : recordsById.values()) {
          if (rec.recordType.equals(existing.recordType)
              && rec.clientRecordId.equals(existing.clientRecordId)) {
            rec = rec.withUid(existing.uid);
            break;
          }
        }
      }
      recordsById.put(rec.uid, rec);
      changeLog.add(new ChangeEntry(changeSeq.incrementAndGet(), false, rec.uid, rec.recordType, rec));
      return rec;
    }
  }

  private List<StoredRecord> queryRecords(
      String recordType,
      Instant start,
      Instant end,
      Set<String> dataOrigins,
      boolean ascending,
      int pageSize) {
    return queryRecordsPage(recordType, start, end, dataOrigins, ascending, pageSize, 0).records;
  }

  private PagedRecords queryRecordsPage(
      String recordType,
      Instant start,
      Instant end,
      Set<String> dataOrigins,
      boolean ascending,
      int pageSize,
      int offset) {
    String canonical = canonicalRecordType(recordType);
    List<StoredRecord> matches = new ArrayList<>();
    synchronized (recordsById) {
      for (StoredRecord r : recordsById.values()) {
        if (!canonical.isEmpty() && !canonical.equals(r.recordType)) continue;
        if (!matchesTimeRange(r, start, end)) continue;
        if (dataOrigins != null
            && !dataOrigins.isEmpty()
            && !dataOrigins.contains(r.dataOriginPackage)) {
          continue;
        }
        matches.add(r);
      }
    }
    Comparator<StoredRecord> cmp =
        Comparator.comparing((StoredRecord r) -> r.startTime).thenComparing(r -> r.uid);
    if (!ascending) cmp = cmp.reversed();
    matches.sort(cmp);
    int safeOffset = Math.max(0, offset);
    if (safeOffset >= matches.size()) {
      return new PagedRecords(Collections.emptyList(), false, matches.size());
    }
    if (pageSize > 0) {
      int endIndex = (int) Math.min((long) safeOffset + pageSize, matches.size());
      boolean hasMore = endIndex < matches.size();
      return new PagedRecords(
          new ArrayList<>(matches.subList(safeOffset, endIndex)), hasMore, endIndex);
    }
    return new PagedRecords(
        new ArrayList<>(matches.subList(safeOffset, matches.size())), false, matches.size());
  }

  private static int parseJetpackPageOffset(String pageToken) {
    if (pageToken == null) return 0;
    String trimmed = pageToken.trim();
    if (trimmed.isEmpty()) return 0;
    if (trimmed.startsWith("hc-page-")) {
      trimmed = trimmed.substring("hc-page-".length());
    }
    try {
      int parsed = Integer.parseInt(trimmed);
      return Math.max(0, parsed);
    } catch (NumberFormatException e) {
      return 0;
    }
  }

  private static String formatJetpackPageToken(int nextOffset) {
    return "hc-page-" + nextOffset;
  }

  private static boolean matchesTimeRange(StoredRecord r, Instant start, Instant end) {
    if (start != null && r.endTime.isBefore(start)) return false;
    if (end != null && r.startTime.isAfter(end)) return false;
    return true;
  }

  private void deleteByTimeRange(String recordType, Instant start, Instant end) {
    String canonical = canonicalRecordType(recordType);
    synchronized (recordsById) {
      List<String> toRemove = new ArrayList<>();
      for (StoredRecord r : recordsById.values()) {
        if (!canonical.isEmpty() && !canonical.equals(r.recordType)) continue;
        if (!matchesTimeRange(r, start, end)) continue;
        toRemove.add(r.uid);
      }
      for (String uid : toRemove) {
        StoredRecord removed = recordsById.remove(uid);
        if (removed != null) {
          changeLog.add(
              new ChangeEntry(changeSeq.incrementAndGet(), true, uid, removed.recordType, null));
        }
      }
    }
  }

  private void deleteByIds(
      String recordType, Collection<String> recordIds, Collection<String> clientRecordIds) {
    String canonical = canonicalRecordType(recordType);
    Set<String> ids = recordIds == null ? Collections.emptySet() : new LinkedHashSet<>(recordIds);
    Set<String> clientIds =
        clientRecordIds == null ? Collections.emptySet() : new LinkedHashSet<>(clientRecordIds);
    synchronized (recordsById) {
      List<String> toRemove = new ArrayList<>();
      for (StoredRecord r : recordsById.values()) {
        if (!canonical.isEmpty() && !canonical.equals(r.recordType)) continue;
        if (ids.contains(r.uid)
            || (r.clientRecordId != null && clientIds.contains(r.clientRecordId))) {
          toRemove.add(r.uid);
        }
      }
      for (String uid : toRemove) {
        StoredRecord removed = recordsById.remove(uid);
        if (removed != null) {
          changeLog.add(
              new ChangeEntry(changeSeq.incrementAndGet(), true, uid, removed.recordType, null));
        }
      }
    }
  }

  private StoredRecord findById(String recordType, String uid) {
    String canonical = canonicalRecordType(recordType);
    synchronized (recordsById) {
      StoredRecord r = recordsById.get(uid);
      if (r == null) return null;
      if (!canonical.isEmpty() && !canonical.equals(r.recordType)) return null;
      return r;
    }
  }

  private StoredRecord findByClientId(String recordType, String clientRecordId) {
    if (clientRecordId == null) return null;
    String canonical = canonicalRecordType(recordType);
    synchronized (recordsById) {
      for (StoredRecord r : recordsById.values()) {
        if (!canonical.isEmpty() && !canonical.equals(r.recordType)) continue;
        if (clientRecordId.equals(r.clientRecordId)) return r;
      }
      return null;
    }
  }

  // ---- Jetpack HealthConnectClient proxy ----

  /**
   * Creates a simulated {@code androidx.health.connect.client.HealthConnectClient} dynamic proxy.
   */
  public Object createJetpackClient(ClassLoader loader) {
    used = true;
    if (sdkStatus != SDK_AVAILABLE) {
      throw new IllegalStateException(
          "Health Connect SDK is not available (status=" + sdkStatus + ")");
    }
    try {
      Class<?> iface =
          Class.forName("androidx.health.connect.client.HealthConnectClient", false, loader);
      if (!iface.isInterface()) return null;
      Object permissionController = createPermissionController(loader);
      return Proxy.newProxyInstance(
          loader,
          new Class<?>[] {iface},
          (proxy, method, args) -> {
            String name = method.getName();
            Object[] safeArgs = HealthConnectReflect.stripContinuation(args);
            switch (name) {
              case "toString":
                return "SimulatedHealthConnectClient";
              case "hashCode":
                return System.identityHashCode(proxy);
              case "equals":
                return safeArgs.length == 1 && proxy == safeArgs[0];
              case "getPermissionController":
                return permissionController;
              case "insertRecords":
                return handleJetpackInsertRecords(safeArgs, loader);
              case "updateRecords":
                handleJetpackUpdateRecords(safeArgs);
                return HealthConnectReflect.kotlinUnit(loader);
              case "deleteRecords":
                handleJetpackDeleteRecords(safeArgs);
                return HealthConnectReflect.kotlinUnit(loader);
              case "readRecord":
                return handleJetpackReadRecord(safeArgs, loader);
              case "readRecords":
                return handleJetpackReadRecords(safeArgs, loader);
              case "aggregate":
                return handleJetpackAggregate(safeArgs, loader);
              case "aggregateGroupByDuration":
              case "aggregateGroupByPeriod":
                return Collections.emptyList();
              case "getChangesToken":
                return handleJetpackGetChangesToken(safeArgs);
              case "getChanges":
                return handleJetpackGetChanges(safeArgs, loader);
              default:
                return defaultReturn(method.getReturnType());
            }
          });
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  private Object createPermissionController(ClassLoader loader) {
    try {
      Class<?> iface =
          Class.forName("androidx.health.connect.client.PermissionController", false, loader);
      if (!iface.isInterface()) return null;
      return Proxy.newProxyInstance(
          loader,
          new Class<?>[] {iface},
          (proxy, method, args) -> {
            String name = method.getName();
            Object[] safeArgs = HealthConnectReflect.stripContinuation(args);
            switch (name) {
              case "toString":
                return "SimulatedHealthConnectPermissionController";
              case "hashCode":
                return System.identityHashCode(proxy);
              case "equals":
                return safeArgs.length == 1 && proxy == safeArgs[0];
              case "getGrantedPermissions":
                return getGrantedPermissions();
              case "revokeAllPermissions":
                revokeAllPermissions();
                return HealthConnectReflect.kotlinUnit(loader);
              default:
                return defaultReturn(method.getReturnType());
            }
          });
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  private Object handleJetpackInsertRecords(Object[] args, ClassLoader loader) {
    List<String> ids = new ArrayList<>();
    if (args.length > 0 && args[0] instanceof Collection<?>) {
      for (Object rec : (Collection<?>) args[0]) {
        if (rec == null) continue;
        StoredRecord stored =
            upsertStoredRecord(HealthConnectReflect.extractStoredRecord(rec, nextId(), false));
        ids.add(stored.uid);
      }
    }
    return HealthConnectReflect.buildJetpackInsertResponse(ids, loader);
  }

  private void handleJetpackUpdateRecords(Object[] args) {
    if (args.length > 0 && args[0] instanceof Collection<?>) {
      for (Object rec : (Collection<?>) args[0]) {
        if (rec == null) continue;
        upsertStoredRecord(HealthConnectReflect.extractStoredRecord(rec, nextId(), false));
      }
    }
  }

  @SuppressWarnings("unchecked")
  private void handleJetpackDeleteRecords(Object[] args) {
    if (args.length < 2) return;
    String type = HealthConnectReflect.extractRecordTypeName(args[0]);
    if (args.length == 2) {
      Instant[] range = HealthConnectReflect.extractTimeRange(args[1]);
      deleteByTimeRange(type, range[0], range[1]);
    } else if (args.length >= 3) {
      Collection<String> ids =
          args[1] instanceof Collection<?> ? (Collection<String>) args[1] : Collections.emptyList();
      Collection<String> clientIds =
          args[2] instanceof Collection<?> ? (Collection<String>) args[2] : Collections.emptyList();
      deleteByIds(type, ids, clientIds);
    }
  }

  private Object handleJetpackReadRecord(Object[] args, ClassLoader loader) {
    if (args.length < 2) return null;
    String type = HealthConnectReflect.extractRecordTypeName(args[0]);
    String id = String.valueOf(args[1]);
    StoredRecord stored = findById(type, id);
    Object record = stored != null ? HealthConnectReflect.toJetpackRecord(stored, loader) : null;
    return HealthConnectReflect.buildJetpackReadRecordResponse(record, loader);
  }

  private Object handleJetpackReadRecords(Object[] args, ClassLoader loader) {
    if (args.length < 1 || args[0] == null) {
      return HealthConnectReflect.buildJetpackReadRecordsResponse(
          Collections.emptyList(), null, loader);
    }
    Object req = args[0];
    String type =
        HealthConnectReflect.extractRecordTypeName(
            HealthConnectReflect.invokeNoArg(req, "getRecordType"));
    Instant[] range =
        HealthConnectReflect.extractTimeRange(
            HealthConnectReflect.invokeNoArg(req, "getTimeRangeFilter"));
    Set<String> origins = extractDataOrigins(HealthConnectReflect.invokeNoArg(req, "getDataOriginFilter"));
    Object ascObj = HealthConnectReflect.invokeNoArg(req, "getAscendingOrder");
    boolean ascending = !(ascObj instanceof Boolean) || (Boolean) ascObj;
    Object pageSizeObj = HealthConnectReflect.invokeNoArg(req, "getPageSize");
    int pageSize = pageSizeObj instanceof Number ? ((Number) pageSizeObj).intValue() : 1000;
    Object pageTokenObj = HealthConnectReflect.invokeNoArg(req, "getPageToken");
    String pageToken = pageTokenObj instanceof String ? (String) pageTokenObj : null;
    int offset = parseJetpackPageOffset(pageToken);

    PagedRecords page =
        queryRecordsPage(type, range[0], range[1], origins, ascending, pageSize, offset);
    List<Object> out = new ArrayList<>(page.records.size());
    for (StoredRecord r : page.records) {
      Object converted = HealthConnectReflect.toJetpackRecord(r, loader);
      if (converted != null) out.add(converted);
    }
    String nextPageToken = page.hasMore ? formatJetpackPageToken(page.nextOffset) : null;
    return HealthConnectReflect.buildJetpackReadRecordsResponse(out, nextPageToken, loader);
  }

  private Object handleJetpackAggregate(Object[] args, ClassLoader loader) {
    Map<String, Long> longValues = new LinkedHashMap<>();
    Map<String, Double> doubleValues = new LinkedHashMap<>();
    Set<String> origins = new LinkedHashSet<>();

    if (args.length > 0 && args[0] != null) {
      Object req = args[0];
      Object metricsObj = HealthConnectReflect.invokeNoArg(req, "getMetrics");
      Instant[] range =
          HealthConnectReflect.extractTimeRange(
              HealthConnectReflect.invokeNoArg(req, "getTimeRangeFilter"));
      Set<String> originFilter =
          extractDataOrigins(HealthConnectReflect.invokeNoArg(req, "getDataOriginFilter"));

      if (metricsObj instanceof Collection<?>) {
        for (Object metric : (Collection<?>) metricsObj) {
          if (metric == null) continue;
          String key = HealthConnectReflect.extractMetricKey(metric);
          String kind = HealthConnectReflect.classifyJetpackMetric(metric);
          computeJetpackMetric(kind, key, range[0], range[1], originFilter, longValues, doubleValues, origins);
        }
      }
    }
    return HealthConnectReflect.buildJetpackAggregationResult(
        longValues, doubleValues, origins, loader);
  }

  private void computeJetpackMetric(
      String kind,
      String key,
      Instant start,
      Instant end,
      Set<String> originFilter,
      Map<String, Long> longValues,
      Map<String, Double> doubleValues,
      Set<String> origins) {
    switch (kind) {
      case "steps_total":
        {
          List<StoredRecord> list = queryRecords(TYPE_STEPS, start, end, originFilter, true, 0);
          if (!list.isEmpty()) {
            long total = 0L;
            for (StoredRecord r : list) {
              total += Math.round(r.numericValue);
              origins.add(r.dataOriginPackage);
            }
            longValues.put(key, total);
          }
          break;
        }
      case "bpm_avg":
      case "bpm_min":
      case "bpm_max":
      case "bpm_count":
        {
          List<StoredRecord> list = queryRecords(TYPE_HEART_RATE, start, end, originFilter, true, 0);
          long sum = 0L;
          long min = Long.MAX_VALUE;
          long max = Long.MIN_VALUE;
          long count = 0L;
          for (StoredRecord r : list) {
            origins.add(r.dataOriginPackage);
            if (r.heartRateSamples.isEmpty()) {
              long v = Math.round(r.numericValue);
              sum += v;
              min = Math.min(min, v);
              max = Math.max(max, v);
              count++;
            } else {
              for (HeartRateSampleData s : r.heartRateSamples) {
                sum += s.bpm;
                min = Math.min(min, s.bpm);
                max = Math.max(max, s.bpm);
                count++;
              }
            }
          }
          if (count > 0) {
            if ("bpm_avg".equals(kind)) longValues.put(key, sum / count);
            else if ("bpm_min".equals(kind)) longValues.put(key, min);
            else if ("bpm_max".equals(kind)) longValues.put(key, max);
            else longValues.put(key, count);
          }
          break;
        }
      case "sleep_duration_total":
        {
          List<StoredRecord> list = queryRecords(TYPE_SLEEP, start, end, originFilter, true, 0);
          if (!list.isEmpty()) {
            long totalMs = 0L;
            for (StoredRecord r : list) {
              totalMs += Math.max(0L, Duration.between(r.startTime, r.endTime).toMillis());
              origins.add(r.dataOriginPackage);
            }
            longValues.put(key, totalMs);
          }
          break;
        }
      case "weight_avg":
      case "weight_min":
      case "weight_max":
        {
          List<StoredRecord> list = queryRecords(TYPE_WEIGHT, start, end, originFilter, true, 0);
          if (!list.isEmpty()) {
            double sum = 0.0;
            double min = Double.MAX_VALUE;
            double max = -Double.MAX_VALUE;
            for (StoredRecord r : list) {
              sum += r.numericValue;
              min = Math.min(min, r.numericValue);
              max = Math.max(max, r.numericValue);
              origins.add(r.dataOriginPackage);
            }
            if ("weight_avg".equals(kind)) doubleValues.put(key, sum / list.size());
            else if ("weight_min".equals(kind)) doubleValues.put(key, min);
            else doubleValues.put(key, max);
          }
          break;
        }
      case "active_calories_total":
        {
          List<StoredRecord> list =
              queryRecords(TYPE_ACTIVE_CALORIES, start, end, originFilter, true, 0);
          if (!list.isEmpty()) {
            double total = 0.0;
            for (StoredRecord r : list) {
              total += r.numericValue;
              origins.add(r.dataOriginPackage);
            }
            doubleValues.put(key, total);
          }
          break;
        }
      case "distance_total":
        {
          List<StoredRecord> list = queryRecords(TYPE_DISTANCE, start, end, originFilter, true, 0);
          if (!list.isEmpty()) {
            double total = 0.0;
            for (StoredRecord r : list) {
              total += r.numericValue;
              origins.add(r.dataOriginPackage);
            }
            doubleValues.put(key, total);
          }
          break;
        }
      case "exercise_duration_total":
        {
          List<StoredRecord> list = queryRecords(TYPE_EXERCISE, start, end, originFilter, true, 0);
          if (!list.isEmpty()) {
            long totalMs = 0L;
            for (StoredRecord r : list) {
              totalMs += Math.max(0L, Duration.between(r.startTime, r.endTime).toMillis());
              origins.add(r.dataOriginPackage);
            }
            longValues.put(key, totalMs);
          }
          break;
        }
      default:
        break;
    }
  }

  private String handleJetpackGetChangesToken(Object[] args) {
    Set<String> recordTypes = new LinkedHashSet<>();
    if (args.length > 0 && args[0] != null) {
      Object typesObj = HealthConnectReflect.invokeNoArg(args[0], "getRecordTypes");
      if (typesObj instanceof Collection<?>) {
        for (Object t : (Collection<?>) typesObj) {
          String canonical = HealthConnectReflect.extractRecordTypeName(t);
          if (!canonical.isEmpty()) recordTypes.add(canonical);
        }
      }
    }
    String token = "hc-token-" + tokenSeq.incrementAndGet();
    synchronized (recordsById) {
      changeTokens.put(token, new ChangeTokenState(changeSeq.get(), recordTypes));
    }
    return token;
  }

  private Object handleJetpackGetChanges(Object[] args, ClassLoader loader) {
    String token = args.length > 0 && args[0] instanceof String ? (String) args[0] : "";
    ChangeTokenState state;
    List<ChangeEntry> matched = new ArrayList<>();
    String nextToken;
    synchronized (recordsById) {
      state = changeTokens.get(token);
      if (state == null) {
        String fresh = "hc-token-" + tokenSeq.incrementAndGet();
        changeTokens.put(fresh, new ChangeTokenState(changeSeq.get(), Collections.emptySet()));
        return HealthConnectReflect.buildJetpackChangesResponse(
            fresh, false, true, Collections.emptyList(), loader);
      }
      for (ChangeEntry entry : changeLog) {
        if (entry.seq <= state.sinceSeq) continue;
        if (!state.recordTypes.isEmpty() && !state.recordTypes.contains(entry.recordType)) continue;
        matched.add(entry);
      }
      nextToken = "hc-token-" + tokenSeq.incrementAndGet();
      changeTokens.put(nextToken, new ChangeTokenState(changeSeq.get(), state.recordTypes));
    }
    return HealthConnectReflect.buildJetpackChangesResponse(
        nextToken, false, false, matched, loader);
  }

  private static Set<String> extractDataOrigins(Object originsObj) {
    if (!(originsObj instanceof Collection<?>)) return Collections.emptySet();
    Set<String> out = new LinkedHashSet<>();
    for (Object o : (Collection<?>) originsObj) {
      String pkg = HealthConnectReflect.stringOrNull(HealthConnectReflect.invokeNoArg(o, "getPackageName"));
      if (pkg != null && !pkg.isEmpty()) out.add(pkg);
    }
    return out;
  }

  private static Object defaultReturn(Class<?> returnType) {
    if (returnType == boolean.class) return false;
    if (returnType == int.class) return 0;
    if (returnType == long.class) return 0L;
    if (returnType == double.class) return 0.0;
    return null;
  }

  // ---- Platform android.health.connect.HealthConnectManager (API 34+) ----

  @SuppressWarnings("unchecked")
  public void platformInsertRecords(
      List<Record> records,
      Executor executor,
      OutcomeReceiver<InsertRecordsResponse, HealthConnectException> callback) {
    used = true;
    Executor exec = executor != null ? executor : main;
    ClassLoader loader = HealthConnectManagerLoader(callback);
    List<Record> inserted = new ArrayList<>();
    if (records != null) {
      for (Record rec : records) {
        if (rec == null) continue;
        StoredRecord stored =
            upsertStoredRecord(HealthConnectReflect.extractStoredRecord(rec, nextId(), true));
        Object converted = HealthConnectReflect.toPlatformRecord(stored, loader);
        inserted.add(converted instanceof Record ? (Record) converted : rec);
      }
    }
    Object resp = HealthConnectReflect.buildPlatformInsertResponse(inserted, loader);
    exec.execute(() -> callback.onResult((InsertRecordsResponse) resp));
  }

  public void platformUpdateRecords(
      List<Record> records,
      Executor executor,
      OutcomeReceiver<Void, HealthConnectException> callback) {
    used = true;
    Executor exec = executor != null ? executor : main;
    if (records != null) {
      for (Record rec : records) {
        if (rec == null) continue;
        upsertStoredRecord(HealthConnectReflect.extractStoredRecord(rec, nextId(), true));
      }
    }
    exec.execute(() -> callback.onResult(null));
  }

  @SuppressWarnings("unchecked")
  public <T extends Record> void platformReadRecords(
      ReadRecordsRequest<T> request,
      Executor executor,
      OutcomeReceiver<ReadRecordsResponse<T>, HealthConnectException> callback) {
    used = true;
    Executor exec = executor != null ? executor : main;
    ClassLoader loader = HealthConnectManagerLoader(callback);
    List<T> out = new ArrayList<>();
    long nextPageToken = -1L;
    if (request != null) {
      String type = HealthConnectReflect.extractRecordTypeName(request.getRecordType());
      if (request instanceof ReadRecordsRequestUsingIds<?>) {
        ReadRecordsRequestUsingIds<T> byIds = (ReadRecordsRequestUsingIds<T>) request;
        for (RecordIdFilter f : byIds.getRecordIdFilters()) {
          StoredRecord r =
              f.getId() != null
                  ? findById(type, f.getId())
                  : findByClientId(type, f.getClientRecordId());
          if (r != null) {
            Object converted = HealthConnectReflect.toPlatformRecord(r, loader);
            if (converted != null) {
              out.add((T) converted);
            }
          }
        }
      } else if (request instanceof ReadRecordsRequestUsingFilters<?>) {
        ReadRecordsRequestUsingFilters<T> byFilters = (ReadRecordsRequestUsingFilters<T>) request;
        Instant[] range = HealthConnectReflect.extractTimeRange(byFilters.getTimeRangeFilter());
        Set<String> origins = extractDataOrigins(byFilters.getDataOrigins());
        long incomingToken = byFilters.getPageToken();
        int offset = incomingToken > 0 ? (int) Math.min(incomingToken, Integer.MAX_VALUE) : 0;
        PagedRecords page =
            queryRecordsPage(
                type,
                range[0],
                range[1],
                origins,
                byFilters.isAscending(),
                byFilters.getPageSize(),
                offset);
        for (StoredRecord r : page.records) {
          Object converted = HealthConnectReflect.toPlatformRecord(r, loader);
          if (converted != null) {
            out.add((T) converted);
          }
        }
        nextPageToken = page.hasMore ? page.nextOffset : -1L;
      }
    }
    Object resp = HealthConnectReflect.buildPlatformReadResponse(out, nextPageToken, loader);
    exec.execute(() -> callback.onResult((ReadRecordsResponse<T>) resp));
  }

  public void platformDeleteRecordsByTimeRange(
      Class<? extends Record> recordType,
      TimeRangeFilter timeRangeFilter,
      Executor executor,
      OutcomeReceiver<Void, HealthConnectException> callback) {
    used = true;
    Executor exec = executor != null ? executor : main;
    String type = HealthConnectReflect.extractRecordTypeName(recordType);
    Instant[] range = HealthConnectReflect.extractTimeRange(timeRangeFilter);
    deleteByTimeRange(type, range[0], range[1]);
    exec.execute(() -> callback.onResult(null));
  }

  public void platformDeleteRecordsByIds(
      List<RecordIdFilter> recordIdFilters,
      Executor executor,
      OutcomeReceiver<Void, HealthConnectException> callback) {
    used = true;
    Executor exec = executor != null ? executor : main;
    if (recordIdFilters != null) {
      for (RecordIdFilter f : recordIdFilters) {
        String type = HealthConnectReflect.extractRecordTypeName(f.getRecordType());
        List<String> ids = f.getId() != null ? List.of(f.getId()) : Collections.emptyList();
        List<String> clientIds =
            f.getClientRecordId() != null
                ? List.of(f.getClientRecordId())
                : Collections.emptyList();
        deleteByIds(type, ids, clientIds);
      }
    }
    exec.execute(() -> callback.onResult(null));
  }

  @SuppressWarnings("unchecked")
  public <T> void platformAggregate(
      AggregateRecordsRequest<T> request,
      Executor executor,
      OutcomeReceiver<AggregateRecordsResponse<T>, HealthConnectException> callback) {
    used = true;
    Executor exec = executor != null ? executor : main;
    Map<Object, Object> valuesByType = new LinkedHashMap<>();
    if (request != null) {
      Instant[] range = HealthConnectReflect.extractTimeRange(request.getTimeRangeFilter());
      Set<String> origins = extractDataOrigins(request.getDataOriginsFilters());
      for (AggregationType<T> aggType : request.getAggregationTypes()) {
        Object val = computePlatformMetric(aggType, range[0], range[1], origins);
        if (val != null) {
          valuesByType.put(aggType, val);
        }
      }
    }
    ClassLoader loader = HealthConnectManagerLoader(callback);
    Object resp = HealthConnectReflect.buildPlatformAggregateResponse(valuesByType, loader);
    exec.execute(() -> callback.onResult((AggregateRecordsResponse<T>) resp));
  }

  private Object computePlatformMetric(
      AggregationType<?> aggType, Instant start, Instant end, Set<String> origins) {
    if (aggType == null) return null;
    if (aggType.equals(StepsRecord.STEPS_COUNT_TOTAL)) {
      List<StoredRecord> list = queryRecords(TYPE_STEPS, start, end, origins, true, 0);
      if (list.isEmpty()) return null;
      long total = 0L;
      for (StoredRecord r : list) total += Math.round(r.numericValue);
      return total;
    }
    if (aggType.equals(HeartRateRecord.BPM_AVG)
        || aggType.equals(HeartRateRecord.BPM_MIN)
        || aggType.equals(HeartRateRecord.BPM_MAX)
        || aggType.equals(HeartRateRecord.HEART_MEASUREMENTS_COUNT)) {
      List<StoredRecord> list = queryRecords(TYPE_HEART_RATE, start, end, origins, true, 0);
      long sum = 0L;
      long min = Long.MAX_VALUE;
      long max = Long.MIN_VALUE;
      long count = 0L;
      for (StoredRecord r : list) {
        if (r.heartRateSamples.isEmpty()) {
          long v = Math.round(r.numericValue);
          sum += v;
          min = Math.min(min, v);
          max = Math.max(max, v);
          count++;
        } else {
          for (HeartRateSampleData s : r.heartRateSamples) {
            sum += s.bpm;
            min = Math.min(min, s.bpm);
            max = Math.max(max, s.bpm);
            count++;
          }
        }
      }
      if (count == 0) return null;
      if (aggType.equals(HeartRateRecord.BPM_AVG)) return sum / count;
      if (aggType.equals(HeartRateRecord.BPM_MIN)) return min;
      if (aggType.equals(HeartRateRecord.BPM_MAX)) return max;
      return count;
    }
    if (aggType.equals(SleepSessionRecord.SLEEP_DURATION_TOTAL)) {
      List<StoredRecord> list = queryRecords(TYPE_SLEEP, start, end, origins, true, 0);
      if (list.isEmpty()) return null;
      long totalMs = 0L;
      for (StoredRecord r : list) {
        totalMs += Math.max(0L, Duration.between(r.startTime, r.endTime).toMillis());
      }
      return totalMs;
    }
    if (aggType.equals(WeightRecord.WEIGHT_AVG)
        || aggType.equals(WeightRecord.WEIGHT_MIN)
        || aggType.equals(WeightRecord.WEIGHT_MAX)) {
      List<StoredRecord> list = queryRecords(TYPE_WEIGHT, start, end, origins, true, 0);
      if (list.isEmpty()) return null;
      double sum = 0.0;
      double min = Double.MAX_VALUE;
      double max = -Double.MAX_VALUE;
      for (StoredRecord r : list) {
        sum += r.numericValue;
        min = Math.min(min, r.numericValue);
        max = Math.max(max, r.numericValue);
      }
      double kg =
          aggType.equals(WeightRecord.WEIGHT_AVG)
              ? sum / list.size()
              : (aggType.equals(WeightRecord.WEIGHT_MIN) ? min : max);
      return Mass.fromGrams(kg * 1000.0);
    }
    if (aggType.equals(ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL)) {
      List<StoredRecord> list = queryRecords(TYPE_ACTIVE_CALORIES, start, end, origins, true, 0);
      if (list.isEmpty()) return null;
      double totalKcal = 0.0;
      for (StoredRecord r : list) totalKcal += r.numericValue;
      return Energy.fromCalories(totalKcal * 1000.0);
    }
    if (aggType.equals(DistanceRecord.DISTANCE_TOTAL)) {
      List<StoredRecord> list = queryRecords(TYPE_DISTANCE, start, end, origins, true, 0);
      if (list.isEmpty()) return null;
      double totalMeters = 0.0;
      for (StoredRecord r : list) totalMeters += r.numericValue;
      return Length.fromMeters(totalMeters);
    }
    if (aggType.equals(ExerciseSessionRecord.EXERCISE_DURATION_TOTAL)) {
      List<StoredRecord> list = queryRecords(TYPE_EXERCISE, start, end, origins, true, 0);
      if (list.isEmpty()) return null;
      long totalMs = 0L;
      for (StoredRecord r : list) {
        totalMs += Math.max(0L, Duration.between(r.startTime, r.endTime).toMillis());
      }
      return totalMs;
    }
    return null;
  }

  private static ClassLoader HealthConnectManagerLoader(Object callback) {
    return callback != null
        ? callback.getClass().getClassLoader()
        : HealthConnectSim.class.getClassLoader();
  }

  // ---- Simulator control command ----

  /**
   * Handles the simulator {@code healthConnect} control command:
   *
   * <ul>
   *   <li>{@code action: "addRecord"} (or {@code addRecord} object): seeds a record ({@code type}:
   *       {@code steps}, {@code heartRate}, {@code weight}, {@code sleep}, {@code calories}, {@code
   *       distance}, {@code exercise}, with {@code start}/{@code end}/{@code time}/{@code value})
   *   <li>{@code action: "grantPermissions"} / {@code grantPermissions}: grants permission strings
   *   <li>{@code action: "revokePermissions"} / {@code revokePermissions}: revokes permission
   *       strings (or {@code "*"} for all)
   *   <li>{@code action: "sdkStatus"} / {@code sdkStatus}: sets {@code SDK_AVAILABLE (3)}, {@code
   *       SDK_UNAVAILABLE (1)}, or {@code SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED (2)}
   *   <li>{@code action: "clear"}: clears records, change log, tokens, permissions, and resets
   *       defaults
   *   <li>{@code action: "state"}: returns the current state snapshot
   * </ul>
   */
  public JSONObject command(JSONObject c) throws JSONException {
    return baseline.afterClear(c, handle(c), this::handle);
  }

  private JSONObject handle(JSONObject c) throws JSONException {
    String action = c.optString("action", "").trim();
    if ("clear".equalsIgnoreCase(action)) {
      clear();
      return describe();
    }
    if ("state".equalsIgnoreCase(action)) {
      return describe();
    }
    if ("revokeAllPermissions".equalsIgnoreCase(action)) {
      revokeAllPermissions();
      return describe();
    }
    if ("addRecord".equalsIgnoreCase(action)) {
      JSONObject recJson = c.optJSONObject("record");
      addRecordFromJson(recJson != null ? recJson : c);
    } else if (c.has("addRecord")) {
      JSONObject recJson = c.optJSONObject("addRecord");
      if (recJson != null) addRecordFromJson(recJson);
    }
    if ("grantPermissions".equalsIgnoreCase(action)) {
      grantPermissions(extractStringList(c, "permissions", "permission"));
    } else if (c.has("grantPermissions")) {
      grantPermissions(extractStringList(c, "grantPermissions", null));
    }
    if ("revokePermissions".equalsIgnoreCase(action)) {
      revokePermissions(extractStringList(c, "permissions", "permission"));
    } else if (c.has("revokePermissions")) {
      revokePermissions(extractStringList(c, "revokePermissions", null));
    }
    if ("sdkStatus".equalsIgnoreCase(action) || c.has("sdkStatus")) {
      Object raw = c.has("sdkStatus") ? c.get("sdkStatus") : c.opt("status");
      if (raw != null) {
        setSdkStatus(parseSdkStatus(raw));
      }
    }
    return describe();
  }

  private void addRecordFromJson(JSONObject r) throws JSONException {
    String typeRaw = r.optString("type", "").trim();
    if (typeRaw.isEmpty()) {
      throw new IllegalArgumentException("healthConnect addRecord requires 'type'");
    }
    String recordType = canonicalRecordType(typeRaw);
    Instant now = Instant.now();
    Instant start =
        r.has("start")
            ? parseInstant(r.get("start"))
            : (r.has("time") ? parseInstant(r.get("time")) : now.minusSeconds(3600));
    Instant end;
    if (TYPE_WEIGHT.equals(recordType) && !r.has("end")) {
      end = start;
    } else if (r.has("end")) {
      end = parseInstant(r.get("end"));
    } else {
      end = start.plusSeconds(3600);
    }
    double value = r.optDouble("value", 0.0);
    String uid = r.optString("id", r.optString("uid", "")).trim();
    if (uid.isEmpty()) uid = nextId();
    String clientRecordId = r.has("clientRecordId") ? r.optString("clientRecordId", null) : null;
    String title = r.has("title") ? r.optString("title", null) : null;
    String notes = r.has("notes") ? r.optString("notes", null) : null;
    int exerciseType = r.optInt("exerciseType", TYPE_EXERCISE.equals(recordType) ? (int) value : 0);
    String dataOrigin = r.optString("dataOrigin", DEFAULT_DATA_ORIGIN);

    List<HeartRateSampleData> samples = new ArrayList<>();
    if (TYPE_HEART_RATE.equals(recordType)) {
      JSONArray samplesArr = r.optJSONArray("samples");
      if (samplesArr != null && samplesArr.length() > 0) {
        double sum = 0.0;
        for (int i = 0; i < samplesArr.length(); i++) {
          JSONObject s = samplesArr.getJSONObject(i);
          Instant t = s.has("time") ? parseInstant(s.get("time")) : start;
          long bpm = s.optLong("bpm", Math.round(value));
          samples.add(new HeartRateSampleData(t, bpm));
          sum += bpm;
        }
        value = sum / samples.size();
      } else {
        samples.add(new HeartRateSampleData(start, Math.round(value)));
      }
    }

    StoredRecord stored =
        new StoredRecord(
            uid,
            clientRecordId,
            recordType,
            start,
            end,
            value,
            samples,
            title,
            notes,
            exerciseType,
            dataOrigin,
            now);
    upsertStoredRecord(stored);
  }

  private static Instant parseInstant(Object raw) {
    if (raw instanceof Number) {
      return Instant.ofEpochMilli(((Number) raw).longValue());
    }
    String s = String.valueOf(raw).trim();
    try {
      return Instant.parse(s);
    } catch (RuntimeException e) {
      return Instant.ofEpochMilli(Long.parseLong(s));
    }
  }

  private static int parseSdkStatus(Object raw) {
    if (raw instanceof Number) {
      return ((Number) raw).intValue();
    }
    String s = String.valueOf(raw).trim().toUpperCase(Locale.ROOT);
    switch (s) {
      case "SDK_AVAILABLE":
      case "AVAILABLE":
      case "3":
        return SDK_AVAILABLE;
      case "SDK_UNAVAILABLE":
      case "UNAVAILABLE":
      case "1":
        return SDK_UNAVAILABLE;
      case "SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED":
      case "UPDATE_REQUIRED":
      case "2":
        return SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED;
      default:
        throw new IllegalArgumentException("Unknown Health Connect sdkStatus: " + raw);
    }
  }

  private static List<String> extractStringList(JSONObject c, String arrayKey, String singleKey)
      throws JSONException {
    List<String> out = new ArrayList<>();
    if (arrayKey != null && c.has(arrayKey)) {
      Object v = c.get(arrayKey);
      if (v instanceof JSONArray) {
        JSONArray arr = (JSONArray) v;
        for (int i = 0; i < arr.length(); i++) {
          out.add(arr.getString(i));
        }
      } else if (v instanceof String) {
        out.add((String) v);
      }
    }
    if (singleKey != null && c.has(singleKey)) {
      out.add(c.getString(singleKey));
    }
    return out;
  }

  public JSONObject describe() throws JSONException {
    JSONArray permsArr = new JSONArray();
    synchronized (grantedPermissions) {
      for (String p : grantedPermissions) permsArr.put(p);
    }
    JSONArray recordsArr = new JSONArray();
    int changeCount;
    synchronized (recordsById) {
      for (StoredRecord r : recordsById.values()) {
        JSONObject item =
            new JSONObject()
                .put("id", r.uid)
                .put("type", r.recordType)
                .put("start", r.startTime.toString())
                .put("end", r.endTime.toString())
                .put("value", r.numericValue)
                .put("dataOrigin", r.dataOriginPackage);
        if (r.clientRecordId != null) item.put("clientRecordId", r.clientRecordId);
        if (r.title != null) item.put("title", r.title);
        recordsArr.put(item);
      }
      changeCount = changeLog.size();
    }
    return new JSONObject()
        .put("sdkStatus", sdkStatus)
        .put("grantedPermissions", permsArr)
        .put("recordCount", recordsArr.length())
        .put("records", recordsArr)
        .put("changeLogSize", changeCount);
  }

  // ---- Internal data model ----

  static final class HeartRateSampleData {
    final Instant time;
    final long bpm;

    HeartRateSampleData(Instant time, long bpm) {
      this.time = time;
      this.bpm = bpm;
    }
  }

  static final class StoredRecord {
    final String uid;
    final String clientRecordId;
    final String recordType;
    final Instant startTime;
    final Instant endTime;
    final double numericValue;
    final List<HeartRateSampleData> heartRateSamples;
    final String title;
    final String notes;
    final int exerciseType;
    final String dataOriginPackage;
    final Instant lastModifiedTime;
    Object rawJetpackRecord;
    Object rawPlatformRecord;

    StoredRecord(
        String uid,
        String clientRecordId,
        String recordType,
        Instant startTime,
        Instant endTime,
        double numericValue,
        List<HeartRateSampleData> heartRateSamples,
        String title,
        String notes,
        int exerciseType,
        String dataOriginPackage,
        Instant lastModifiedTime) {
      this.uid = uid;
      this.clientRecordId = clientRecordId;
      this.recordType = recordType;
      this.startTime = startTime;
      this.endTime = endTime;
      this.numericValue = numericValue;
      this.heartRateSamples =
          heartRateSamples == null
              ? Collections.emptyList()
              : Collections.unmodifiableList(new ArrayList<>(heartRateSamples));
      this.title = title;
      this.notes = notes;
      this.exerciseType = exerciseType;
      this.dataOriginPackage = dataOriginPackage;
      this.lastModifiedTime = lastModifiedTime;
    }

    StoredRecord withUid(String newUid) {
      StoredRecord copy =
          new StoredRecord(
              newUid,
              clientRecordId,
              recordType,
              startTime,
              endTime,
              numericValue,
              heartRateSamples,
              title,
              notes,
              exerciseType,
              dataOriginPackage,
              lastModifiedTime);
      copy.rawJetpackRecord = this.rawJetpackRecord;
      copy.rawPlatformRecord = this.rawPlatformRecord;
      return copy;
    }
  }

  static final class ChangeEntry {
    final long seq;
    final boolean deletion;
    final String recordId;
    final String recordType;
    final StoredRecord record;

    ChangeEntry(long seq, boolean deletion, String recordId, String recordType, StoredRecord record) {
      this.seq = seq;
      this.deletion = deletion;
      this.recordId = recordId;
      this.recordType = recordType;
      this.record = record;
    }
  }

  private static final class ChangeTokenState {
    final long sinceSeq;
    final Set<String> recordTypes;

    ChangeTokenState(long sinceSeq, Set<String> recordTypes) {
      this.sinceSeq = sinceSeq;
      this.recordTypes = new LinkedHashSet<>(recordTypes);
    }
  }

  private static final class PagedRecords {
    final List<StoredRecord> records;
    final boolean hasMore;
    final int nextOffset;

    PagedRecords(List<StoredRecord> records, boolean hasMore, int nextOffset) {
      this.records = records;
      this.hasMore = hasMore;
      this.nextOffset = nextOffset;
    }
  }
}
