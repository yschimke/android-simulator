package com.google.android.gms.home.matter.commissioning;

import android.content.IntentSender;
import com.google.android.gms.tasks.Task;

/**
 * Test-only mirror of {@code com.google.android.gms.home.matter.commissioning.CommissioningClient}.
 */
public interface CommissioningClient {
  Task<IntentSender> commissionDevice(CommissioningRequest request);

  Task<IntentSender> shareDevice(ShareDeviceRequest request);
}
