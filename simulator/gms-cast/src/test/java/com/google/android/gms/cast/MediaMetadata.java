package com.google.android.gms.cast;

import java.util.HashMap;
import java.util.Map;

/** Minimal SDK mirror of {@code com.google.android.gms.cast.MediaMetadata} for unit tests. */
public class MediaMetadata {

  public static final String KEY_TITLE = "com.google.android.gms.cast.metadata.TITLE";

  private final Map<String, String> strings = new HashMap<>();

  public void putString(String key, String value) {
    strings.put(key, value);
  }

  public String getString(String key) {
    return strings.get(key);
  }
}
