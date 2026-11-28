package com.google.android.gms.nearby.connection;

/** Test mirror of {@code com.google.android.gms.nearby.connection.PayloadTransferUpdate}. */
public final class PayloadTransferUpdate {

  public interface Status {
    int SUCCESS = 1;
    int FAILURE = 2;
    int IN_PROGRESS = 3;
    int CANCELED = 4;
  }

  private final long payloadId;
  private final int status;
  private final long totalBytes;
  private final long bytesTransferred;

  public PayloadTransferUpdate(
      long payloadId, int status, long totalBytes, long bytesTransferred) {
    this.payloadId = payloadId;
    this.status = status;
    this.totalBytes = totalBytes;
    this.bytesTransferred = bytesTransferred;
  }

  public long getPayloadId() {
    return payloadId;
  }

  public int getStatus() {
    return status;
  }

  public long getTotalBytes() {
    return totalBytes;
  }

  public long getBytesTransferred() {
    return bytesTransferred;
  }

  public static final class Builder {
    private long payloadId;
    private int status;
    private long totalBytes;
    private long bytesTransferred;

    public Builder setPayloadId(long payloadId) {
      this.payloadId = payloadId;
      return this;
    }

    public Builder setStatus(int status) {
      this.status = status;
      return this;
    }

    public Builder setTotalBytes(long totalBytes) {
      this.totalBytes = totalBytes;
      return this;
    }

    public Builder setBytesTransferred(long bytesTransferred) {
      this.bytesTransferred = bytesTransferred;
      return this;
    }

    public PayloadTransferUpdate build() {
      return new PayloadTransferUpdate(payloadId, status, totalBytes, bytesTransferred);
    }
  }
}
