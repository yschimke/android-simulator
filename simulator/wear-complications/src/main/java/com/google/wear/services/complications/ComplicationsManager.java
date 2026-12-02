package com.google.wear.services.complications;

import android.content.ComponentName;
import android.content.Context;
import android.os.OutcomeReceiver;
import ee.schimke.composeai.simulator.ComplicationSlots;
import ee.schimke.composeai.simulator.wear.complications.WearComplications;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;

/**
 * The Wear SDK's complications service as the simulator's watch has it ({@code
 * Sdk.getWearManager(context, ComplicationsManager.class)}, through the {@code wear-complications}
 * plugin). androidx.wear.watchface's {@code ComplicationDataSourceUpdateRequester} uses it on a
 * watch with the Wear SDK: without it, a data source's update request (Horologist's media sample
 * asks on every track change) failed with {@code NoClassDefFoundError} and took playback down
 * with it.
 *
 * <p>The active configs are the watch face's slots whose data source is one of the calling app's
 * services ({@link ComplicationSlots}, bound with the {@code watchface} command). {@link
 * #updateComplication} records the data and has the host ask that source again, which is how its
 * slot on the face gets the new data; for a slot that is not active it fails, as the system does.
 * Apps compile against the real library and never package it, so this copy is the only one.
 */
public class ComplicationsManager {

  private final String packageName;

  public ComplicationsManager(Context context) {
    this.packageName = context.getPackageName();
  }

  /** The active slots whose data source is in this app. */
  public void getActiveComplicationConfigsAsync(
      Executor executor, OutcomeReceiver<List<ActiveComplicationConfig>, Exception> receiver) {
    List<ActiveComplicationConfig> configs = new ArrayList<>();
    for (ComplicationSlots.Slot slot : ComplicationSlots.active()) {
      if (!packageName.equals(slot.component.getPackageName())) continue;
      configs.add(
          new ActiveComplicationConfig(
              new ComplicationSlotConfig(slot.id, slot.component, slot.type),
              ActiveComplicationConfig.TARGET_WATCH_FACE_SAFETY_DEFAULT));
    }
    executor.execute(() -> receiver.onResult(configs));
  }

  /**
   * Pushes {@code data} to slot {@code complicationId}. The receiver hears a non-null result on
   * success: androidx's {@code suspendForOutcomeReceiver} resumes only on one.
   */
  public void updateComplication(
      int complicationId,
      ComplicationData data,
      Executor executor,
      OutcomeReceiver<Boolean, Exception> receiver) {
    ComponentName source = null;
    for (ComplicationSlots.Slot slot : ComplicationSlots.active()) {
      if (slot.id == complicationId && packageName.equals(slot.component.getPackageName())) {
        source = slot.component;
        break;
      }
    }
    if (source == null || data == null) {
      String why =
          data == null
              ? "no data for complication " + complicationId
              : "complication " + complicationId + " is not active for " + packageName;
      executor.execute(() -> receiver.onError(new IllegalArgumentException(why)));
      return;
    }
    WearComplications.recordUpdate(complicationId, source, data);
    ComplicationSlots.requestUpdate(complicationId, source);
    executor.execute(() -> receiver.onResult(Boolean.TRUE));
  }
}
