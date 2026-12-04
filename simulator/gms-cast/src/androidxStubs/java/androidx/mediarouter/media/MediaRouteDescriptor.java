package androidx.mediarouter.media;

import android.content.IntentFilter;

/** Compile-only stand-in: the APK's own androidx.mediarouter supplies the class at run time. */
public final class MediaRouteDescriptor {
  public static final class Builder {
    public Builder(String id, String name) {}

    public Builder setDescription(String description) {
      return this;
    }

    public Builder setEnabled(boolean enabled) {
      return this;
    }

    public Builder setConnectionState(int state) {
      return this;
    }

    public Builder setCanDisconnect(boolean canDisconnect) {
      return this;
    }

    public Builder addControlFilter(IntentFilter filter) {
      return this;
    }

    public Builder setPlaybackType(int type) {
      return this;
    }

    public Builder setDeviceType(int type) {
      return this;
    }

    public Builder setVolumeHandling(int handling) {
      return this;
    }

    public Builder setVolume(int volume) {
      return this;
    }

    public Builder setVolumeMax(int max) {
      return this;
    }

    public MediaRouteDescriptor build() {
      return null;
    }
  }
}
