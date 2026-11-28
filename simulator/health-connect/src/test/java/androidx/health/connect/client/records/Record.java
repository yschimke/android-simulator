package androidx.health.connect.client.records;

import androidx.health.connect.client.metadata.Metadata;

/** Test mirror of Jetpack {@code Record}. */
public interface Record {
  Metadata getMetadata();
}
