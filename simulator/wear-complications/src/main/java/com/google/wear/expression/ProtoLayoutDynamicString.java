package com.google.wear.expression;

import java.util.Arrays;

/**
 * A ProtoLayout dynamic string expression as the Wear SDK carries it: the serialized {@code
 * DynamicBuilders.DynamicString} proto, opaque to the simulator, which keeps the bytes for whoever
 * reads the complication.
 */
public final class ProtoLayoutDynamicString {

  private final byte[] bytes;

  private ProtoLayoutDynamicString(byte[] bytes) {
    this.bytes = bytes.clone();
  }

  /** Wraps a serialized expression. */
  public static ProtoLayoutDynamicString fromBytes(byte[] bytes) {
    return new ProtoLayoutDynamicString(bytes);
  }

  /** The serialized expression. */
  public byte[] toBytes() {
    return bytes.clone();
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof ProtoLayoutDynamicString
        && Arrays.equals(bytes, ((ProtoLayoutDynamicString) o).bytes);
  }

  @Override
  public int hashCode() {
    return Arrays.hashCode(bytes);
  }

  @Override
  public String toString() {
    return "ProtoLayoutDynamicString(" + bytes.length + " bytes)";
  }
}
