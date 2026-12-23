package com.google.firebase.installations.remote;

/** Test-only stand-in for a registered installation. */
public class InstallationResponse {
  public enum ResponseCode {
    OK
  }

  public String fid;
  public String refreshToken;
  public TokenResult authToken;
  public ResponseCode code;

  public static Builder builder() {
    return new Builder();
  }

  public static class Builder {
    private final InstallationResponse result = new InstallationResponse();

    public Builder setFid(String fid) {
      result.fid = fid;
      return this;
    }

    public Builder setRefreshToken(String token) {
      result.refreshToken = token;
      return this;
    }

    public Builder setAuthToken(TokenResult token) {
      result.authToken = token;
      return this;
    }

    public Builder setResponseCode(ResponseCode code) {
      result.code = code;
      return this;
    }

    public InstallationResponse build() {
      return result;
    }
  }
}
