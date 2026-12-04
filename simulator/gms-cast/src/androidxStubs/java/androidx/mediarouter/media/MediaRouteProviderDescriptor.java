package androidx.mediarouter.media;

/** Compile-only stand-in: the APK's own androidx.mediarouter supplies the class at run time. */
public final class MediaRouteProviderDescriptor {
  public static final class Builder {
    public Builder addRoute(MediaRouteDescriptor route) {
      return this;
    }

    public MediaRouteProviderDescriptor build() {
      return null;
    }
  }
}
