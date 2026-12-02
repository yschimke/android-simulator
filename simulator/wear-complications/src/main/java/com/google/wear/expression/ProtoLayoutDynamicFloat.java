package com.google.wear.expression;

import java.util.Arrays;

/**
 * A ProtoLayout dynamic float expression as the Wear SDK carries it: the serialized {@code
 * DynamicBuilders.DynamicFloat} proto, opaque to the simulator, which keeps the bytes for whoever
 * reads the complication.
 */
public final class ProtoLayoutDynamicFloat {

  private final byte[] bytes;

  private ProtoLayoutDynamicFloat(byte[] bytes) {
    this.bytes = bytes.clone();
  }

  /** Wraps a serialized expression. */
  public static ProtoLayoutDynamicFloat fromBytes(byte[] bytes) {
    return new ProtoLayoutDynamicFloat(bytes);
  }

  /** The serialized expression. */
  public byte[] toBytes() {
    return bytes.clone();
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof ProtoLayoutDynamicFloat
        && Arrays.equals(bytes, ((ProtoLayoutDynamicFloat) o).bytes);
  }

  @Override
  public int hashCode() {
    return Arrays.hashCode(bytes);
  }

  @Override
  public String toString() {
    return "ProtoLayoutDynamicFloat(" + bytes.length + " bytes)";
  }
}
