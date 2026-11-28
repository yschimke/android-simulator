package com.google.android.gms.pay;

import android.app.Activity;
import com.google.android.gms.tasks.Task;

/** Test-only mirror of {@code com.google.android.gms.pay.PayClient}. */
public interface PayClient {
  Task<Integer> getPayApiAvailabilityStatus(int... requestTypes);

  void savePasses(String passJson, Activity activity, int requestCode);

  void savePassesJwt(String jwt, Activity activity, int requestCode);
}
