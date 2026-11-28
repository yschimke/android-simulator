package com.google.android.gms.auth.blockstore;

import java.util.Collections;
import java.util.List;

public class DeleteBytesRequest {
  private final List<String> keys;
  private final boolean deleteAll;

  public DeleteBytesRequest(List<String> keys, boolean deleteAll) {
    this.keys = keys == null ? Collections.emptyList() : keys;
    this.deleteAll = deleteAll;
  }

  public List<String> getKeys() {
    return keys;
  }

  public boolean getDeleteAll() {
    return deleteAll;
  }
}
