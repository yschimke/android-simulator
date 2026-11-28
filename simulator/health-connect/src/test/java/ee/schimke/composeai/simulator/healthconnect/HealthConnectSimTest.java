package ee.schimke.composeai.simulator.healthconnect;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import androidx.health.connect.client.HealthConnectClient;
import androidx.health.connect.client.PermissionController;
import androidx.health.connect.client.aggregate.AggregationResult;
import androidx.health.connect.client.changes.Change;
import androidx.health.connect.client.changes.DeletionChange;
import androidx.health.connect.client.changes.UpsertionChange;
import androidx.health.connect.client.metadata.DataOrigin;
import androidx.health.connect.client.metadata.Metadata;
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord;
import androidx.health.connect.client.records.DistanceRecord;
import androidx.health.connect.client.records.ExerciseSessionRecord;
import androidx.health.connect.client.records.HeartRateRecord;
import androidx.health.connect.client.records.Record;
import androidx.health.connect.client.records.SleepSessionRecord;
import androidx.health.connect.client.records.StepsRecord;
import androidx.health.connect.client.records.WeightRecord;
import androidx.health.connect.client.request.AggregateRequest;
import androidx.health.connect.client.request.ChangesTokenRequest;
import androidx.health.connect.client.request.ReadRecordsRequest;
import androidx.health.connect.client.response.ChangesResponse;
import androidx.health.connect.client.response.InsertRecordsResponse;
import androidx.health.connect.client.response.ReadRecordResponse;
import androidx.health.connect.client.response.ReadRecordsResponse;
import androidx.health.connect.client.time.TimeRangeFilter;
import androidx.health.connect.client.units.Energy;
import androidx.health.connect.client.units.Length;
import androidx.health.connect.client.units.Mass;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class HealthConnectSimTest {

  private HealthConnectSim sim;
  private ClassLoader loader;
  private HealthConnectClient client;

  @Before
  public void setUp() {
    sim = HealthConnectSim.installForTest(Runnable::run);
    loader = getClass().getClassLoader();
    client = (HealthConnectClient) sim.createJetpackClient(loader);
  }

  @After
  public void tearDown() {
    HealthConnectSim.resetCurrent();
  }

  @Test
  public void sdkStatusDefaultsToAvailableAndControlsClientCreation() throws Exception {
    assertEquals(HealthConnectSim.SDK_AVAILABLE, sim.getSdkStatus());
    assertNotNull(client);

    sim.command(new JSONObject().put("sdkStatus", HealthConnectSim.SDK_UNAVAILABLE));
    assertEquals(HealthConnectSim.SDK_UNAVAILABLE, sim.getSdkStatus());
    try {
      sim.createJetpackClient(loader);
      fail("Expected IllegalStateException when SDK is unavailable");
    } catch (IllegalStateException expected) {
    }

    sim.command(
        new JSONObject()
            .put("action", "sdkStatus")
            .put("sdkStatus", "SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED"));
    assertEquals(HealthConnectSim.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED, sim.getSdkStatus());

    sim.command(new JSONObject().put("sdkStatus", "available"));
    assertEquals(HealthConnectSim.SDK_AVAILABLE, sim.getSdkStatus());
    assertNotNull(sim.createJetpackClient(loader));
  }

  @Test
  public void permissionsGrantRevokeAndRevokeAll() throws Exception {
    PermissionController perms = client.getPermissionController();
    assertNotNull(perms);
    assertTrue(perms.getGrantedPermissions().isEmpty());

    sim.command(
        new JSONObject()
            .put("action", "grantPermissions")
            .put(
                "permissions",
                new JSONArray()
                    .put("android.permission.health.READ_STEPS")
                    .put("android.permission.health.WRITE_STEPS")
                    .put("android.permission.health.READ_HEART_RATE")));

    Set<String> granted = perms.getGrantedPermissions();
    assertEquals(3, granted.size());
    assertTrue(granted.contains("android.permission.health.READ_STEPS"));
    assertTrue(granted.contains("android.permission.health.READ_HEART_RATE"));

    sim.command(
        new JSONObject()
            .put("revokePermissions", new JSONArray().put("android.permission.health.WRITE_STEPS")));
    granted = perms.getGrantedPermissions();
    assertEquals(2, granted.size());
    assertFalse(granted.contains("android.permission.health.WRITE_STEPS"));

    perms.revokeAllPermissions();
    assertTrue(perms.getGrantedPermissions().isEmpty());
  }

  @Test
  public void insertReadUpdateAndDeleteRecords() {
    Instant t0 = Instant.parse("2026-06-01T08:00:00Z");
    Instant t1 = Instant.parse("2026-06-01T09:00:00Z");
    Instant t2 = Instant.parse("2026-06-01T10:00:00Z");
    Instant t3 = Instant.parse("2026-06-01T11:00:00Z");

    StepsRecord morning =
        new StepsRecord(
            t0,
            ZoneOffset.UTC,
            t1,
            ZoneOffset.UTC,
            2500L,
            new Metadata("", "client-morning", new DataOrigin("com.example.fit")));
    StepsRecord lateMorning =
        new StepsRecord(t2, ZoneOffset.UTC, t3, ZoneOffset.UTC, 4000L, Metadata.EMPTY);

    InsertRecordsResponse inserted = client.insertRecords(List.of(morning, lateMorning));
    assertEquals(2, inserted.getRecordIdsList().size());
    String morningId = inserted.getRecordIdsList().get(0);
    String lateId = inserted.getRecordIdsList().get(1);

    ReadRecordResponse<StepsRecord> single = client.readRecord(StepsRecord.class, morningId);
    assertNotNull(single.getRecord());
    assertEquals(2500L, single.getRecord().getCount());

    // Time range filtering
    ReadRecordsResponse<StepsRecord> earlyOnly =
        client.readRecords(
            new ReadRecordsRequest<>(
                StepsRecord.class, TimeRangeFilter.between(t0, Instant.parse("2026-06-01T09:30:00Z"))));
    assertEquals(1, earlyOnly.getRecords().size());
    assertEquals(2500L, earlyOnly.getRecords().get(0).getCount());

    // Update by clientRecordId replaces existing record without duplicating
    StepsRecord updatedMorning =
        new StepsRecord(
            t0,
            ZoneOffset.UTC,
            t1,
            ZoneOffset.UTC,
            3100L,
            new Metadata("", "client-morning", new DataOrigin("com.example.fit")));
    client.updateRecords(List.of(updatedMorning));
    assertEquals(2, sim.recordCount());
    assertEquals(3100L, client.readRecord(StepsRecord.class, morningId).getRecord().getCount());

    // Delete by ID
    client.deleteRecords(StepsRecord.class, List.of(lateId), Collections.emptyList());
    assertEquals(1, sim.recordCount());

    // Delete by time range
    client.deleteRecords(StepsRecord.class, TimeRangeFilter.between(t0, t1));
    assertEquals(0, sim.recordCount());
  }

  @Test
  public void aggregateComputesMetricsAcrossRecordTypes() {
    Instant t0 = Instant.parse("2026-06-02T06:00:00Z");
    Instant t1 = Instant.parse("2026-06-02T07:00:00Z");
    Instant t2 = Instant.parse("2026-06-02T08:00:00Z");
    Instant t3 = Instant.parse("2026-06-02T14:00:00Z");

    client.insertRecords(
        List.of(
            new StepsRecord(t0, ZoneOffset.UTC, t1, ZoneOffset.UTC, 1500L, Metadata.EMPTY),
            new StepsRecord(t1, ZoneOffset.UTC, t2, ZoneOffset.UTC, 3500L, Metadata.EMPTY),
            new HeartRateRecord(
                t0,
                ZoneOffset.UTC,
                t1,
                ZoneOffset.UTC,
                List.of(
                    new HeartRateRecord.Sample(t0, 60L),
                    new HeartRateRecord.Sample(t0.plusSeconds(60), 100L),
                    new HeartRateRecord.Sample(t0.plusSeconds(120), 80L)),
                Metadata.EMPTY),
            new SleepSessionRecord(
                t0, ZoneOffset.UTC, t2, ZoneOffset.UTC, "Nap", null, Collections.emptyList(), Metadata.EMPTY),
            new WeightRecord(t0, ZoneOffset.UTC, Mass.kilograms(70.0), Metadata.EMPTY),
            new WeightRecord(t1, ZoneOffset.UTC, Mass.kilograms(72.0), Metadata.EMPTY),
            new ActiveCaloriesBurnedRecord(
                t0, ZoneOffset.UTC, t1, ZoneOffset.UTC, Energy.kilocalories(320.5), Metadata.EMPTY),
            new DistanceRecord(
                t0, ZoneOffset.UTC, t1, ZoneOffset.UTC, Length.meters(4200.0), Metadata.EMPTY),
            new ExerciseSessionRecord(
                t1, ZoneOffset.UTC, t2, ZoneOffset.UTC, 56, "Morning Run", null, Metadata.EMPTY)));

    AggregationResult agg =
        client.aggregate(
            new AggregateRequest(
                Set.of(
                    StepsRecord.COUNT_TOTAL,
                    HeartRateRecord.BPM_AVG,
                    HeartRateRecord.BPM_MIN,
                    HeartRateRecord.BPM_MAX,
                    HeartRateRecord.MEASUREMENTS_COUNT,
                    SleepSessionRecord.SLEEP_DURATION_TOTAL,
                    WeightRecord.WEIGHT_AVG,
                    WeightRecord.WEIGHT_MIN,
                    WeightRecord.WEIGHT_MAX,
                    ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL,
                    DistanceRecord.DISTANCE_TOTAL,
                    ExerciseSessionRecord.EXERCISE_DURATION_TOTAL),
                TimeRangeFilter.between(t0, t3)));

    assertEquals(Long.valueOf(5000L), agg.get(StepsRecord.COUNT_TOTAL));
    assertEquals(Long.valueOf(80L), agg.get(HeartRateRecord.BPM_AVG));
    assertEquals(Long.valueOf(60L), agg.get(HeartRateRecord.BPM_MIN));
    assertEquals(Long.valueOf(100L), agg.get(HeartRateRecord.BPM_MAX));
    assertEquals(Long.valueOf(3L), agg.get(HeartRateRecord.MEASUREMENTS_COUNT));
    assertEquals(Duration.ofHours(2), agg.get(SleepSessionRecord.SLEEP_DURATION_TOTAL));
    assertEquals(71.0, agg.get(WeightRecord.WEIGHT_AVG).getInKilograms(), 0.001);
    assertEquals(70.0, agg.get(WeightRecord.WEIGHT_MIN).getInKilograms(), 0.001);
    assertEquals(72.0, agg.get(WeightRecord.WEIGHT_MAX).getInKilograms(), 0.001);
    assertEquals(
        320.5, agg.get(ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL).getInKilocalories(), 0.001);
    assertEquals(4200.0, agg.get(DistanceRecord.DISTANCE_TOTAL).getInMeters(), 0.001);
    assertEquals(Duration.ofHours(1), agg.get(ExerciseSessionRecord.EXERCISE_DURATION_TOTAL));

    // Out-of-range query returns null metrics
    AggregationResult emptyAgg =
        client.aggregate(
            new AggregateRequest(
                Set.of(StepsRecord.COUNT_TOTAL),
                TimeRangeFilter.between(
                    Instant.parse("2025-01-01T00:00:00Z"), Instant.parse("2025-01-02T00:00:00Z"))));
    assertNull(emptyAgg.get(StepsRecord.COUNT_TOTAL));
  }

  @Test
  public void changeTokensTrackUpsertionsDeletionsAndExpiration() throws Exception {
    String token =
        client.getChangesToken(new ChangesTokenRequest(Set.of(StepsRecord.class)));
    assertNotNull(token);

    Instant t0 = Instant.parse("2026-06-03T09:00:00Z");
    Instant t1 = Instant.parse("2026-06-03T10:00:00Z");

    // Insert a WeightRecord (should be filtered out) and a StepsRecord (should appear)
    client.insertRecords(
        List.of(new WeightRecord(t0, ZoneOffset.UTC, Mass.kilograms(68.5), Metadata.EMPTY)));
    InsertRecordsResponse stepIns =
        client.insertRecords(
            List.of(new StepsRecord(t0, ZoneOffset.UTC, t1, ZoneOffset.UTC, 1234L, Metadata.EMPTY)));
    String stepId = stepIns.getRecordIdsList().get(0);

    ChangesResponse resp1 = client.getChanges(token);
    assertFalse(resp1.getChangesTokenExpired());
    assertFalse(resp1.getHasMore());
    assertEquals(1, resp1.getChanges().size());
    Change c1 = resp1.getChanges().get(0);
    assertTrue(c1 instanceof UpsertionChange);
    assertEquals(1234L, ((StepsRecord) ((UpsertionChange) c1).getRecord()).getCount());

    // Delete the steps record and fetch from next token
    client.deleteRecords(StepsRecord.class, List.of(stepId), Collections.emptyList());
    ChangesResponse resp2 = client.getChanges(resp1.getNextChangesToken());
    assertFalse(resp2.getChangesTokenExpired());
    assertEquals(1, resp2.getChanges().size());
    assertTrue(resp2.getChanges().get(0) instanceof DeletionChange);
    assertEquals(stepId, ((DeletionChange) resp2.getChanges().get(0)).getRecordId());

    // Clear expires previous tokens
    sim.command(new JSONObject().put("action", "clear"));
    ChangesResponse expired = client.getChanges(resp2.getNextChangesToken());
    assertTrue(expired.getChangesTokenExpired());
    assertTrue(expired.getChanges().isEmpty());
  }

  @Test
  public void controlCommandSeedsRecordsReadableByJetpackClient() throws Exception {
    Instant start = Instant.parse("2026-06-04T07:00:00Z");
    Instant end = Instant.parse("2026-06-04T08:00:00Z");

    sim.command(
        new JSONObject()
            .put("action", "addRecord")
            .put("type", "steps")
            .put("start", start.toString())
            .put("end", end.toString())
            .put("value", 6789));
    sim.command(
        new JSONObject()
            .put("action", "addRecord")
            .put("type", "heartRate")
            .put("start", start.toString())
            .put("end", end.toString())
            .put("value", 72));
    sim.command(
        new JSONObject()
            .put("action", "addRecord")
            .put("type", "weight")
            .put("time", start.toString())
            .put("value", 75.5));
    sim.command(
        new JSONObject()
            .put("action", "addRecord")
            .put("type", "sleep")
            .put("start", start.toString())
            .put("end", end.toString())
            .put("title", "Night Sleep"));
    sim.command(
        new JSONObject()
            .put("action", "addRecord")
            .put("type", "calories")
            .put("start", start.toString())
            .put("end", end.toString())
            .put("value", 450.0));
    sim.command(
        new JSONObject()
            .put("action", "addRecord")
            .put("type", "distance")
            .put("start", start.toString())
            .put("end", end.toString())
            .put("value", 5100.0));
    sim.command(
        new JSONObject()
            .put("action", "addRecord")
            .put("type", "exercise")
            .put("start", start.toString())
            .put("end", end.toString())
            .put("exerciseType", 56)
            .put("title", "Run"));

    JSONObject state = sim.command(new JSONObject().put("action", "state"));
    assertEquals(7, state.getInt("recordCount"));
    assertEquals(HealthConnectSim.SDK_AVAILABLE, state.getInt("sdkStatus"));

    TimeRangeFilter all = TimeRangeFilter.between(start.minusSeconds(60), end.plusSeconds(60));
    assertEquals(
        6789L,
        client.readRecords(new ReadRecordsRequest<>(StepsRecord.class, all)).getRecords().get(0).getCount());
    assertEquals(
        72L,
        client
            .readRecords(new ReadRecordsRequest<>(HeartRateRecord.class, all))
            .getRecords()
            .get(0)
            .getSamples()
            .get(0)
            .getBeatsPerMinute());
    assertEquals(
        75.5,
        client
            .readRecords(new ReadRecordsRequest<>(WeightRecord.class, all))
            .getRecords()
            .get(0)
            .getWeight()
            .getInKilograms(),
        0.001);
    assertEquals(
        "Night Sleep",
        client
            .readRecords(new ReadRecordsRequest<>(SleepSessionRecord.class, all))
            .getRecords()
            .get(0)
            .getTitle());
    assertEquals(
        450.0,
        client
            .readRecords(new ReadRecordsRequest<>(ActiveCaloriesBurnedRecord.class, all))
            .getRecords()
            .get(0)
            .getEnergy()
            .getInKilocalories(),
        0.001);
    assertEquals(
        5100.0,
        client
            .readRecords(new ReadRecordsRequest<>(DistanceRecord.class, all))
            .getRecords()
            .get(0)
            .getDistance()
            .getInMeters(),
        0.001);
    assertEquals(
        "Run",
        client
            .readRecords(new ReadRecordsRequest<>(ExerciseSessionRecord.class, all))
            .getRecords()
            .get(0)
            .getTitle());
  }

  @Test
  public void genericRecordTypeIsStoredAndRetrievable() {
    Instant t = Instant.parse("2026-06-05T12:00:00Z");
    CustomHydrationRecord hydration = new CustomHydrationRecord(t, 0.5, Metadata.EMPTY);
    InsertRecordsResponse ins = client.insertRecords(List.of(hydration));
    assertEquals(1, ins.getRecordIdsList().size());

    ReadRecordsResponse<CustomHydrationRecord> read =
        client.readRecords(
            new ReadRecordsRequest<>(
                CustomHydrationRecord.class,
                TimeRangeFilter.between(t.minusSeconds(10), t.plusSeconds(10))));
    assertEquals(1, read.getRecords().size());
    assertEquals(0.5, read.getRecords().get(0).getLiters(), 0.001);
    assertEquals(ins.getRecordIdsList().get(0), read.getRecords().get(0).getMetadata().getId());
  }

  @Test
  public void readRecordsReturnsAssignedMetadataIdAndSupportsUpdateAndDeleteById() {
    String token = client.getChangesToken(new ChangesTokenRequest(Set.of(StepsRecord.class)));
    Instant t0 = Instant.parse("2026-06-06T08:00:00Z");
    Instant t1 = Instant.parse("2026-06-06T09:00:00Z");

    InsertRecordsResponse ins =
        client.insertRecords(
            List.of(
                new StepsRecord(t0, ZoneOffset.UTC, t1, ZoneOffset.UTC, 1800L, Metadata.EMPTY)));
    String assignedId = ins.getRecordIdsList().get(0);
    assertTrue(assignedId.startsWith("hc-"));

    // readRecords returns the assigned hc-* ID
    ReadRecordsResponse<StepsRecord> listResp =
        client.readRecords(
            new ReadRecordsRequest<>(
                StepsRecord.class,
                TimeRangeFilter.between(t0.minusSeconds(60), t1.plusSeconds(60))));
    assertEquals(1, listResp.getRecords().size());
    StepsRecord returned = listResp.getRecords().get(0);
    assertEquals(assignedId, returned.getMetadata().getId());

    // readRecord returns the assigned hc-* ID
    ReadRecordResponse<StepsRecord> singleResp = client.readRecord(StepsRecord.class, assignedId);
    assertEquals(assignedId, singleResp.getRecord().getMetadata().getId());

    // UpsertionChange returns the assigned hc-* ID
    ChangesResponse changes = client.getChanges(token);
    assertEquals(1, changes.getChanges().size());
    UpsertionChange upsert = (UpsertionChange) changes.getChanges().get(0);
    assertEquals(assignedId, upsert.getRecord().getMetadata().getId());

    // Editing the returned record and calling updateRecords updates in place (no duplicate)
    StepsRecord edited =
        new StepsRecord(
            returned.getStartTime(),
            ZoneOffset.UTC,
            returned.getEndTime(),
            ZoneOffset.UTC,
            2400L,
            returned.getMetadata());
    client.updateRecords(List.of(edited));
    assertEquals(1, sim.recordCount());
    StepsRecord afterUpdate = client.readRecord(StepsRecord.class, assignedId).getRecord();
    assertEquals(assignedId, afterUpdate.getMetadata().getId());
    assertEquals(2400L, afterUpdate.getCount());

    // Deleting by the returned metadata ID removes the record
    client.deleteRecords(
        StepsRecord.class, List.of(afterUpdate.getMetadata().getId()), Collections.emptyList());
    assertEquals(0, sim.recordCount());

    // withUid path: inserting by clientRecordId with empty ID preserves existing hc-* UID
    StepsRecord firstClientRec =
        new StepsRecord(
            t0,
            ZoneOffset.UTC,
            t1,
            ZoneOffset.UTC,
            500L,
            new Metadata("", "client-sync-1", new DataOrigin("com.example.sync")));
    String clientUid = client.insertRecords(List.of(firstClientRec)).getRecordIdsList().get(0);
    StepsRecord secondClientRec =
        new StepsRecord(
            t0,
            ZoneOffset.UTC,
            t1,
            ZoneOffset.UTC,
            900L,
            new Metadata("", "client-sync-1", new DataOrigin("com.example.sync")));
    client.updateRecords(List.of(secondClientRec));
    assertEquals(1, sim.recordCount());
    StepsRecord reread =
        client
            .readRecords(
                new ReadRecordsRequest<>(
                    StepsRecord.class,
                    TimeRangeFilter.between(t0.minusSeconds(60), t1.plusSeconds(60))))
            .getRecords()
            .get(0);
    assertEquals(clientUid, reread.getMetadata().getId());
    assertEquals(900L, reread.getCount());
  }

  @Test
  public void controlCommandSeedsRecordsReadableByPlatformManager() throws Exception {
    Instant start = Instant.parse("2026-06-07T07:00:00Z");
    Instant end = Instant.parse("2026-06-07T08:00:00Z");

    sim.command(
        new JSONObject()
            .put("action", "addRecord")
            .put("type", "steps")
            .put("clientRecordId", "seeded-steps-1")
            .put("start", start.toString())
            .put("end", end.toString())
            .put("value", 4321));
    sim.command(
        new JSONObject()
            .put("action", "addRecord")
            .put("type", "heartRate")
            .put("start", start.toString())
            .put("end", end.toString())
            .put("value", 78));
    sim.command(
        new JSONObject()
            .put("action", "addRecord")
            .put("type", "weight")
            .put("time", start.toString())
            .put("value", 70.5));
    sim.command(
        new JSONObject()
            .put("action", "addRecord")
            .put("type", "sleep")
            .put("start", start.toString())
            .put("end", end.toString())
            .put("title", "Deep Sleep"));
    sim.command(
        new JSONObject()
            .put("action", "addRecord")
            .put("type", "calories")
            .put("start", start.toString())
            .put("end", end.toString())
            .put("value", 310.0));
    sim.command(
        new JSONObject()
            .put("action", "addRecord")
            .put("type", "distance")
            .put("start", start.toString())
            .put("end", end.toString())
            .put("value", 3200.0));
    sim.command(
        new JSONObject()
            .put("action", "addRecord")
            .put("type", "exercise")
            .put("start", start.toString())
            .put("end", end.toString())
            .put("exerciseType", 56)
            .put("title", "Tempo Run"));

    android.health.connect.TimeInstantRangeFilter all =
        new android.health.connect.TimeInstantRangeFilter.Builder()
            .setStartTime(start.minusSeconds(60))
            .setEndTime(end.plusSeconds(60))
            .build();

    android.health.connect.ReadRecordsResponse<android.health.connect.datatypes.StepsRecord> steps =
        platformRead(
            new android.health.connect.ReadRecordsRequestUsingFilters.Builder<>(
                    android.health.connect.datatypes.StepsRecord.class)
                .setTimeRangeFilter(all)
                .build());
    assertEquals(1, steps.getRecords().size());
    assertEquals(4321L, steps.getRecords().get(0).getCount());
    String seededStepsId = steps.getRecords().get(0).getMetadata().getId();
    assertTrue(seededStepsId.startsWith("hc-"));

    // Read by IDs (both UID and clientRecordId) also synthesizes seeded platform records
    android.health.connect.ReadRecordsResponse<android.health.connect.datatypes.StepsRecord> byId =
        platformRead(
            new android.health.connect.ReadRecordsRequestUsingIds.Builder<>(
                    android.health.connect.datatypes.StepsRecord.class)
                .addId(seededStepsId)
                .build());
    assertEquals(1, byId.getRecords().size());
    assertEquals(4321L, byId.getRecords().get(0).getCount());

    android.health.connect.ReadRecordsResponse<android.health.connect.datatypes.StepsRecord>
        byClientId =
            platformRead(
                new android.health.connect.ReadRecordsRequestUsingIds.Builder<>(
                        android.health.connect.datatypes.StepsRecord.class)
                    .addClientRecordId("seeded-steps-1")
                    .build());
    assertEquals(1, byClientId.getRecords().size());
    assertEquals(seededStepsId, byClientId.getRecords().get(0).getMetadata().getId());

    android.health.connect.ReadRecordsResponse<android.health.connect.datatypes.HeartRateRecord>
        hr =
            platformRead(
                new android.health.connect.ReadRecordsRequestUsingFilters.Builder<>(
                        android.health.connect.datatypes.HeartRateRecord.class)
                    .setTimeRangeFilter(all)
                    .build());
    assertEquals(1, hr.getRecords().size());
    assertEquals(78L, hr.getRecords().get(0).getSamples().get(0).getBeatsPerMinute());

    android.health.connect.ReadRecordsResponse<android.health.connect.datatypes.WeightRecord>
        weight =
            platformRead(
                new android.health.connect.ReadRecordsRequestUsingFilters.Builder<>(
                        android.health.connect.datatypes.WeightRecord.class)
                    .setTimeRangeFilter(all)
                    .build());
    assertEquals(1, weight.getRecords().size());
    assertEquals(70500.0, weight.getRecords().get(0).getWeight().getInGrams(), 0.01);

    android.health.connect.ReadRecordsResponse<android.health.connect.datatypes.SleepSessionRecord>
        sleep =
            platformRead(
                new android.health.connect.ReadRecordsRequestUsingFilters.Builder<>(
                        android.health.connect.datatypes.SleepSessionRecord.class)
                    .setTimeRangeFilter(all)
                    .build());
    assertEquals(1, sleep.getRecords().size());
    assertEquals("Deep Sleep", sleep.getRecords().get(0).getTitle().toString());

    android.health.connect.ReadRecordsResponse<
            android.health.connect.datatypes.ActiveCaloriesBurnedRecord>
        calories =
            platformRead(
                new android.health.connect.ReadRecordsRequestUsingFilters.Builder<>(
                        android.health.connect.datatypes.ActiveCaloriesBurnedRecord.class)
                    .setTimeRangeFilter(all)
                    .build());
    assertEquals(1, calories.getRecords().size());
    assertEquals(310000.0, calories.getRecords().get(0).getEnergy().getInCalories(), 0.01);

    android.health.connect.ReadRecordsResponse<android.health.connect.datatypes.DistanceRecord>
        distance =
            platformRead(
                new android.health.connect.ReadRecordsRequestUsingFilters.Builder<>(
                        android.health.connect.datatypes.DistanceRecord.class)
                    .setTimeRangeFilter(all)
                    .build());
    assertEquals(1, distance.getRecords().size());
    assertEquals(3200.0, distance.getRecords().get(0).getDistance().getInMeters(), 0.01);

    android.health.connect.ReadRecordsResponse<
            android.health.connect.datatypes.ExerciseSessionRecord>
        exercise =
            platformRead(
                new android.health.connect.ReadRecordsRequestUsingFilters.Builder<>(
                        android.health.connect.datatypes.ExerciseSessionRecord.class)
                    .setTimeRangeFilter(all)
                    .build());
    assertEquals(1, exercise.getRecords().size());
    assertEquals("Tempo Run", exercise.getRecords().get(0).getTitle().toString());
    assertEquals(56, exercise.getRecords().get(0).getExerciseType());
  }

  @Test
  public void readRecordsPaginationAcrossJetpackAndPlatform() {
    Instant base = Instant.parse("2026-06-08T08:00:00Z");
    for (int i = 0; i < 5; i++) {
      Instant s = base.plusSeconds(i * 3600L);
      Instant e = s.plusSeconds(1800L);
      client.insertRecords(
          List.of(
              new StepsRecord(
                  s, ZoneOffset.UTC, e, ZoneOffset.UTC, (i + 1) * 100L, Metadata.EMPTY)));
    }

    // Jetpack pagination: pageSize = 2 across 5 records -> pages of 2, 2, 1
    TimeRangeFilter jetpackRange =
        TimeRangeFilter.between(base.minusSeconds(60), base.plusSeconds(6 * 3600L));
    List<Long> jetpackCounts = new java.util.ArrayList<>();
    String token = null;
    int jetpackPages = 0;
    do {
      ReadRecordsResponse<StepsRecord> resp =
          client.readRecords(
              new ReadRecordsRequest<>(
                  StepsRecord.class, jetpackRange, Collections.emptySet(), true, 2, token));
      for (StepsRecord r : resp.getRecords()) {
        jetpackCounts.add(r.getCount());
      }
      token = resp.getPageToken();
      jetpackPages++;
      if (jetpackPages < 3) {
        assertNotNull("Expected continuation pageToken on page " + jetpackPages, token);
      } else {
        assertNull("Expected null pageToken on final page", token);
      }
    } while (token != null);
    assertEquals(3, jetpackPages);
    assertEquals(List.of(100L, 200L, 300L, 400L, 500L), jetpackCounts);

    // Platform pagination: pageSize = 2 across 5 records -> pages of 2, 2, 1
    android.health.connect.TimeInstantRangeFilter platformRange =
        new android.health.connect.TimeInstantRangeFilter.Builder()
            .setStartTime(base.minusSeconds(60))
            .setEndTime(base.plusSeconds(6 * 3600L))
            .build();
    List<Long> platformCounts = new java.util.ArrayList<>();
    long platformToken = -1L;
    int platformPages = 0;
    do {
      android.health.connect.ReadRecordsRequestUsingFilters.Builder<
              android.health.connect.datatypes.StepsRecord>
          builder =
              new android.health.connect.ReadRecordsRequestUsingFilters.Builder<>(
                      android.health.connect.datatypes.StepsRecord.class)
                  .setTimeRangeFilter(platformRange)
                  .setAscending(true)
                  .setPageSize(2);
      if (platformToken >= 0) {
        builder.setPageToken(platformToken);
      }
      android.health.connect.ReadRecordsResponse<android.health.connect.datatypes.StepsRecord>
          resp = platformRead(builder.build());
      for (android.health.connect.datatypes.StepsRecord r : resp.getRecords()) {
        platformCounts.add(r.getCount());
      }
      platformToken = resp.getNextPageToken();
      platformPages++;
      if (platformPages < 3) {
        assertTrue(
            "Expected non-negative nextPageToken on page " + platformPages, platformToken >= 0);
      } else {
        assertEquals("Expected -1 nextPageToken on final page", -1L, platformToken);
      }
    } while (platformToken >= 0);
    assertEquals(3, platformPages);
    assertEquals(List.of(100L, 200L, 300L, 400L, 500L), platformCounts);
  }

  private <T extends android.health.connect.datatypes.Record>
      android.health.connect.ReadRecordsResponse<T> platformRead(
          android.health.connect.ReadRecordsRequest<T> request) {
    java.util.concurrent.atomic.AtomicReference<android.health.connect.ReadRecordsResponse<T>> ref =
        new java.util.concurrent.atomic.AtomicReference<>();
    sim.platformReadRecords(request, Runnable::run, ref::set);
    assertNotNull("Expected platformReadRecords callback to deliver a response", ref.get());
    return ref.get();
  }

  public static final class CustomHydrationRecord implements Record {
    private final Instant time;
    private final double liters;
    private final Metadata metadata;

    public CustomHydrationRecord(Instant time, double liters, Metadata metadata) {
      this.time = time;
      this.liters = liters;
      this.metadata = metadata;
    }

    public Instant getTime() {
      return time;
    }

    public double getLiters() {
      return liters;
    }

    @Override
    public Metadata getMetadata() {
      return metadata;
    }
  }
}
