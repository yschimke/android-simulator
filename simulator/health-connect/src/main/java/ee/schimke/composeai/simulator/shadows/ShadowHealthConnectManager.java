package ee.schimke.composeai.simulator.shadows;

import android.health.connect.AggregateRecordsRequest;
import android.health.connect.AggregateRecordsResponse;
import android.health.connect.HealthConnectException;
import android.health.connect.HealthConnectManager;
import android.health.connect.InsertRecordsResponse;
import android.health.connect.ReadRecordsRequest;
import android.health.connect.ReadRecordsResponse;
import android.health.connect.RecordIdFilter;
import android.health.connect.TimeRangeFilter;
import android.health.connect.datatypes.Record;
import android.os.Build;
import android.os.OutcomeReceiver;
import ee.schimke.composeai.simulator.healthconnect.HealthConnectSim;
import java.util.List;
import java.util.concurrent.Executor;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * Shadow for Android platform {@code android.health.connect.HealthConnectManager} (API 34+),
 * backed by {@link HealthConnectSim}.
 */
@Implements(value = HealthConnectManager.class, minSdk = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
public class ShadowHealthConnectManager {

  @Implementation
  protected void insertRecords(
      List<Record> records,
      Executor executor,
      OutcomeReceiver<InsertRecordsResponse, HealthConnectException> callback) {
    HealthConnectSim.getOrCreate().platformInsertRecords(records, executor, callback);
  }

  @Implementation
  protected void updateRecords(
      List<Record> records,
      Executor executor,
      OutcomeReceiver<Void, HealthConnectException> callback) {
    HealthConnectSim.getOrCreate().platformUpdateRecords(records, executor, callback);
  }

  @Implementation
  protected <T extends Record> void readRecords(
      ReadRecordsRequest<T> request,
      Executor executor,
      OutcomeReceiver<ReadRecordsResponse<T>, HealthConnectException> callback) {
    HealthConnectSim.getOrCreate().platformReadRecords(request, executor, callback);
  }

  @Implementation
  protected void deleteRecords(
      Class<? extends Record> recordType,
      TimeRangeFilter timeRangeFilter,
      Executor executor,
      OutcomeReceiver<Void, HealthConnectException> callback) {
    HealthConnectSim.getOrCreate()
        .platformDeleteRecordsByTimeRange(recordType, timeRangeFilter, executor, callback);
  }

  @Implementation
  protected void deleteRecords(
      List<RecordIdFilter> recordIdFilters,
      Executor executor,
      OutcomeReceiver<Void, HealthConnectException> callback) {
    HealthConnectSim.getOrCreate().platformDeleteRecordsByIds(recordIdFilters, executor, callback);
  }

  @Implementation
  protected <T> void aggregate(
      AggregateRecordsRequest<T> request,
      Executor executor,
      OutcomeReceiver<AggregateRecordsResponse<T>, HealthConnectException> callback) {
    HealthConnectSim.getOrCreate().platformAggregate(request, executor, callback);
  }
}
