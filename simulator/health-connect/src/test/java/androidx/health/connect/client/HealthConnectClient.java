package androidx.health.connect.client;

import androidx.health.connect.client.aggregate.AggregationResult;
import androidx.health.connect.client.records.Record;
import androidx.health.connect.client.request.AggregateRequest;
import androidx.health.connect.client.request.ChangesTokenRequest;
import androidx.health.connect.client.request.ReadRecordsRequest;
import androidx.health.connect.client.response.ChangesResponse;
import androidx.health.connect.client.response.InsertRecordsResponse;
import androidx.health.connect.client.response.ReadRecordResponse;
import androidx.health.connect.client.response.ReadRecordsResponse;
import androidx.health.connect.client.time.TimeRangeFilter;
import java.util.List;

/** Test mirror of Jetpack {@code androidx.health.connect.client.HealthConnectClient}. */
public interface HealthConnectClient {

  int SDK_UNAVAILABLE = 1;
  int SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED = 2;
  int SDK_AVAILABLE = 3;

  PermissionController getPermissionController();

  InsertRecordsResponse insertRecords(List<? extends Record> records);

  void updateRecords(List<? extends Record> records);

  void deleteRecords(
      Class<? extends Record> recordType, List<String> recordIdsList, List<String> clientRecordIdsList);

  void deleteRecords(Class<? extends Record> recordType, TimeRangeFilter timeRangeFilter);

  <T extends Record> ReadRecordResponse<T> readRecord(Class<T> recordType, String recordId);

  <T extends Record> ReadRecordsResponse<T> readRecords(ReadRecordsRequest<T> request);

  AggregationResult aggregate(AggregateRequest request);

  String getChangesToken(ChangesTokenRequest request);

  ChangesResponse getChanges(String changesToken);
}
