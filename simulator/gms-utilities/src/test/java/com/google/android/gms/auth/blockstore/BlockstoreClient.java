package com.google.android.gms.auth.blockstore;

import com.google.android.gms.tasks.Task;

public interface BlockstoreClient {
  String DEFAULT_BYTES_DATA_KEY =
      "com.google.android.gms.auth.blockstore.DEFAULT_BYTES_DATA_KEY";

  Task<Integer> storeBytes(StoreBytesData storeBytesData);

  Task<byte[]> retrieveBytes();

  Task<RetrieveBytesResponse> retrieveBytes(RetrieveBytesRequest retrieveBytesRequest);

  Task<Boolean> deleteBytes(DeleteBytesRequest deleteBytesRequest);

  Task<Boolean> isEndToEndEncryptionAvailable();
}
