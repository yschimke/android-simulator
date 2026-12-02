package com.google.wear.services.complications;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Data an app pushes to a complication slot with {@link ComplicationsManager#updateComplication}:
 * its type (the wire {@code ComplicationType}) and whichever fields the app set. The simulator
 * keeps them as given; {@link #fields()} lists the ones set, for the {@code wearComplications}
 * command.
 */
public final class ComplicationData {

  private final int type;
  private final Map<String, Object> values;

  private ComplicationData(int type, Map<String, Object> values) {
    this.type = type;
    this.values = Collections.unmodifiableMap(new LinkedHashMap<>(values));
  }

  /** The wire complication type. */
  public int getType() {
    return type;
  }

  /** The fields the app set, by name ({@code shortText}, {@code rangedValue}, …). */
  public Map<String, Object> fields() {
    return values;
  }

  public android.graphics.drawable.Icon getBurnInProtectionIcon() {
    return (android.graphics.drawable.Icon) values.get("burnInProtectionIcon");
  }
  public android.graphics.drawable.Icon getBurnInProtectionSmallImage() {
    return (android.graphics.drawable.Icon) values.get("burnInProtectionSmallImage");
  }
  public int[] getColorRamp() {
    return (int[]) values.get("colorRamp");
  }
  public boolean isColorRampInterpolated() {
    Object v = values.get("colorRampInterpolated");
    return v == null ? false : (Boolean) v;
  }
  public ComplicationText getContentDescription() {
    return (ComplicationText) values.get("contentDescription");
  }
  public android.content.ComponentName getDataSource() {
    return (android.content.ComponentName) values.get("dataSource");
  }
  public int getDisplayPolicy() {
    Object v = values.get("displayPolicy");
    return v == null ? 0 : (Integer) v;
  }
  public int getElementBackgroundColor() {
    Object v = values.get("elementBackgroundColor");
    return v == null ? 0 : (Integer) v;
  }
  public int[] getElementColors() {
    return (int[]) values.get("elementColors");
  }
  public float[] getElementWeights() {
    return (float[]) values.get("elementWeights");
  }
  public long getEndDateTimeMillis() {
    Object v = values.get("endDateTimeMillis");
    return v == null ? 0L : (Long) v;
  }
  public android.os.PersistableBundle getExtras() {
    return (android.os.PersistableBundle) values.get("extras");
  }
  public android.graphics.drawable.Icon getIcon() {
    return (android.graphics.drawable.Icon) values.get("icon");
  }
  public ComplicationData getInvalidatedData() {
    return (ComplicationData) values.get("invalidatedData");
  }
  public android.graphics.drawable.Icon getLargeImage() {
    return (android.graphics.drawable.Icon) values.get("largeImage");
  }
  public ComplicationText getLongText() {
    return (ComplicationText) values.get("longText");
  }
  public ComplicationText getLongTitle() {
    return (ComplicationText) values.get("longTitle");
  }
  public int getPersistencePolicy() {
    Object v = values.get("persistencePolicy");
    return v == null ? 0 : (Integer) v;
  }
  public ComplicationData getPlaceholder() {
    return (ComplicationData) values.get("placeholder");
  }
  public com.google.wear.expression.ProtoLayoutDynamicFloat getRangedDynamicValue() {
    return (com.google.wear.expression.ProtoLayoutDynamicFloat) values.get("rangedDynamicValue");
  }
  public float getRangedMaxValue() {
    Object v = values.get("rangedMaxValue");
    return v == null ? 0f : (Float) v;
  }
  public float getRangedMinValue() {
    Object v = values.get("rangedMinValue");
    return v == null ? 0f : (Float) v;
  }
  public float getRangedValue() {
    Object v = values.get("rangedValue");
    return v == null ? 0f : (Float) v;
  }
  public int getRangedValueType() {
    Object v = values.get("rangedValueType");
    return v == null ? 0 : (Integer) v;
  }
  public ComplicationText getShortText() {
    return (ComplicationText) values.get("shortText");
  }
  public ComplicationText getShortTitle() {
    return (ComplicationText) values.get("shortTitle");
  }
  public android.graphics.drawable.Icon getSmallImage() {
    return (android.graphics.drawable.Icon) values.get("smallImage");
  }
  public int getSmallImageStyle() {
    Object v = values.get("smallImageStyle");
    return v == null ? 0 : (Integer) v;
  }
  public long getStartDateTimeMillis() {
    Object v = values.get("startDateTimeMillis");
    return v == null ? 0L : (Long) v;
  }
  public android.app.PendingIntent getTapAction() {
    return (android.app.PendingIntent) values.get("tapAction");
  }
  public float getTargetValue() {
    Object v = values.get("targetValue");
    return v == null ? 0f : (Float) v;
  }
  public long getTimelineEndEpochSecond() {
    Object v = values.get("timelineEndEpochSecond");
    return v == null ? 0L : (Long) v;
  }
  @SuppressWarnings("unchecked")
  public java.util.Collection<ComplicationData> getTimelineEntries() {
    return (java.util.Collection<ComplicationData>) values.get("timelineEntries");
  }
  public long getTimelineStartEpochSecond() {
    Object v = values.get("timelineStartEpochSecond");
    return v == null ? 0L : (Long) v;
  }

  /** Builds {@link ComplicationData}. */
  public static final class Builder {
    private final int type;
    private final Map<String, Object> values = new LinkedHashMap<>();

    public Builder(int type) {
      this.type = type;
    }

    public Builder(ComplicationData data) {
      this.type = data.type;
      this.values.putAll(data.values);
    }

    public Builder setBurnInProtectionIcon(android.graphics.drawable.Icon value) {
      values.put("burnInProtectionIcon", value);
      return this;
    }
    public Builder setBurnInProtectionSmallImage(android.graphics.drawable.Icon value) {
      values.put("burnInProtectionSmallImage", value);
      return this;
    }
    public Builder setColorRamp(int[] value) {
      values.put("colorRamp", value);
      return this;
    }
    public Builder setColorRampInterpolated(boolean value) {
      values.put("colorRampInterpolated", value);
      return this;
    }
    public Builder setContentDescription(ComplicationText value) {
      values.put("contentDescription", value);
      return this;
    }
    public Builder setDataSource(android.content.ComponentName value) {
      values.put("dataSource", value);
      return this;
    }
    public Builder setDisplayPolicy(int value) {
      values.put("displayPolicy", value);
      return this;
    }
    public Builder setElementBackgroundColor(int value) {
      values.put("elementBackgroundColor", value);
      return this;
    }
    public Builder setElementColors(int[] value) {
      values.put("elementColors", value);
      return this;
    }
    public Builder setElementWeights(float[] value) {
      values.put("elementWeights", value);
      return this;
    }
    public Builder setEndDateTimeMillis(long value) {
      values.put("endDateTimeMillis", value);
      return this;
    }
    public Builder setExtras(android.os.PersistableBundle value) {
      values.put("extras", value);
      return this;
    }
    public Builder setIcon(android.graphics.drawable.Icon value) {
      values.put("icon", value);
      return this;
    }
    public Builder setInvalidatedData(ComplicationData value) {
      values.put("invalidatedData", value);
      return this;
    }
    public Builder setLargeImage(android.graphics.drawable.Icon value) {
      values.put("largeImage", value);
      return this;
    }
    public Builder setLongText(ComplicationText value) {
      values.put("longText", value);
      return this;
    }
    public Builder setLongTitle(ComplicationText value) {
      values.put("longTitle", value);
      return this;
    }
    public Builder setPersistencePolicy(int value) {
      values.put("persistencePolicy", value);
      return this;
    }
    public Builder setPlaceholder(ComplicationData value) {
      values.put("placeholder", value);
      return this;
    }
    public Builder setRangedDynamicValue(com.google.wear.expression.ProtoLayoutDynamicFloat value) {
      values.put("rangedDynamicValue", value);
      return this;
    }
    public Builder setRangedMaxValue(float value) {
      values.put("rangedMaxValue", value);
      return this;
    }
    public Builder setRangedMinValue(float value) {
      values.put("rangedMinValue", value);
      return this;
    }
    public Builder setRangedValue(float value) {
      values.put("rangedValue", value);
      return this;
    }
    public Builder setRangedValueType(int value) {
      values.put("rangedValueType", value);
      return this;
    }
    public Builder setShortText(ComplicationText value) {
      values.put("shortText", value);
      return this;
    }
    public Builder setShortTitle(ComplicationText value) {
      values.put("shortTitle", value);
      return this;
    }
    public Builder setSmallImage(android.graphics.drawable.Icon value) {
      values.put("smallImage", value);
      return this;
    }
    public Builder setSmallImageStyle(int value) {
      values.put("smallImageStyle", value);
      return this;
    }
    public Builder setStartDateTimeMillis(long value) {
      values.put("startDateTimeMillis", value);
      return this;
    }
    public Builder setTapAction(android.app.PendingIntent value) {
      values.put("tapAction", value);
      return this;
    }
    public Builder setTargetValue(float value) {
      values.put("targetValue", value);
      return this;
    }
    public Builder setTimelineEndEpochSecond(long value) {
      values.put("timelineEndEpochSecond", value);
      return this;
    }
    public Builder setTimelineEntries(java.util.Collection<ComplicationData> value) {
      values.put("timelineEntries", value);
      return this;
    }
    public Builder setTimelineStartEpochSecond(long value) {
      values.put("timelineStartEpochSecond", value);
      return this;
    }

    public ComplicationData build() {
      return new ComplicationData(type, values);
    }
  }
}
