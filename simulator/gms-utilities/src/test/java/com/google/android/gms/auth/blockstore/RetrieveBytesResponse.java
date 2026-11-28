package com.google.android.gms.auth.blockstore;

import android.os.Bundle;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class RetrieveBytesResponse {
  private final Map<String, BlockstoreData> dataMap;

  public RetrieveBytesResponse(Bundle bundle, List<BlockstoreData> blockstoreDataList) {
    Map<String, BlockstoreData> map = new LinkedHashMap<>();
    if (blockstoreDataList != null) {
      for (BlockstoreData data : blockstoreDataList) {
        map.put(data.key, data);
      }
    }
    this.dataMap = Collections.unmodifiableMap(map);
  }

  public Map<String, BlockstoreData> getBlockstoreDataMap() {
    return dataMap;
  }

  public static class BlockstoreData {
    private final byte[] bytes;
    final String key;

    BlockstoreData(byte[] bytes, String key) {
      this.bytes = bytes;
      this.key = key;
    }

    public byte[] getBytes() {
      return bytes;
    }
  }
}
