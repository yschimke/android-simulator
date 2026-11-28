package com.google.android.gms.threadnetwork;

import com.google.android.gms.tasks.Task;
import java.util.List;

/** Test-only mirror of {@code com.google.android.gms.threadnetwork.ThreadNetworkClient}. */
public interface ThreadNetworkClient {
  Task<IntentSenderResult> getPreferredCredentials();

  Task<Void> addCredentials(
      ThreadBorderAgent borderAgent, ThreadNetworkCredentials credentials);

  Task<Void> removeCredentials(ThreadBorderAgent borderAgent);

  Task<Integer> isPreferredCredentials(ThreadNetworkCredentials credentials);

  Task<List<ThreadNetworkCredentials>> getAllCredentials();
}
