package com.google.android.gms.auth.blockstore;

import java.util.Collections;
import java.util.List;

public class RetrieveBytesRequest {
  private final List<String> keys;
  private final boolean retrieveAll;

  public RetrieveBytesRequest(List<String> keys, boolean retrieveAll) {
    this.keys = keys == null ? Collections.emptyList() : keys;
    this.retrieveAll = retrieveAll;
  }

  public List<String> getKeys() {
    return keys;
  }

  public boolean getRetrieveAll() {
    return retrieveAll;
  }
}
