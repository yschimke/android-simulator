package com.google.android.gms.auth.api.identity;

/** {@code AuthorizationRequest}, with the scopes the app asks for. */
public final class TestAuthorizationRequest {
  private final java.util.List<TestScope> scopes;

  TestAuthorizationRequest(String... uris) {
    scopes = new java.util.ArrayList<>();
    for (String uri : uris) scopes.add(new TestScope(uri));
  }

  public java.util.List<TestScope> getRequestedScopes() {
    return scopes;
  }

  public static Object of(String... uris) {
    return new TestAuthorizationRequest(uris);
  }
}
