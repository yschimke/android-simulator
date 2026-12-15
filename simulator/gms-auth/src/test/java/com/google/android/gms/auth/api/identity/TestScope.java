package com.google.android.gms.auth.api.identity;

/** {@code Scope}. */
public final class TestScope {
  private final String uri;

  TestScope(String uri) {
    this.uri = uri;
  }

  public String getScopeUri() {
    return uri;
  }
}
