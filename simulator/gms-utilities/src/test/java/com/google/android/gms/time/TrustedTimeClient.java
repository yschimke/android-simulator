package com.google.android.gms.time;

import com.google.android.gms.tasks.Task;
import java.time.Instant;

public interface TrustedTimeClient {
  Long computeCurrentUnixEpochMillis();

  Instant computeCurrentInstant();

  Task<Void> dispose();
}
