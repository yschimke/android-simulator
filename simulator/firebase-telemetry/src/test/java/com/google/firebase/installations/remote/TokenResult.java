package com.google.firebase.installations.remote;

/** Test-only stand-in for an installation's token. */
public class TokenResult {
  public enum ResponseCode {
    OK
  }

  public String token;
  public long expires;
  public ResponseCode code;

  public static Builder builder() {
    return new Builder();
  }

  public static class Builder {
    private final TokenResult result = new TokenResult();

    public Builder setToken(String token) {
      result.token = token;
      return this;
    }

    public Builder setTokenExpirationTimestamp(long seconds) {
      result.expires = seconds;
      return this;
    }

    public Builder setResponseCode(ResponseCode code) {
      result.code = code;
      return this;
    }

    public TokenResult build() {
      return result;
    }
  }
}
