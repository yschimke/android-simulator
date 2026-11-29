package ee.schimke.composeai.simulator.net;

import java.io.ByteArrayOutputStream;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * The pcapng blocks a capture is made of (draft-ietf-opsawg-pcapng), little-endian: a section
 * header, one interface of raw IP packets ({@code LINKTYPE_RAW}), name resolution records, and
 * enhanced packet blocks. Plus the IPv4, IPv6 and TCP headers that frame each segment, with real
 * checksums so Wireshark's validation (off by default) passes too.
 */
final class Pcapng {
  private Pcapng() {}

  static final int SECTION_HEADER = 0x0A0D0D0A;
  static final int INTERFACE_DESCRIPTION = 0x00000001;
  static final int NAME_RESOLUTION = 0x00000004;
  static final int ENHANCED_PACKET = 0x00000006;
  static final int BYTE_ORDER_MAGIC = 0x1A2B3C4D;

  /** Raw IP: each packet starts with its IPv4 or IPv6 header. */
  static final int LINKTYPE_RAW = 101;

  static final int TCP_FIN = 0x01;
  static final int TCP_SYN = 0x02;
  static final int TCP_RST = 0x04;
  static final int TCP_PSH = 0x08;
  static final int TCP_ACK = 0x10;

  private static final int IPV4_HEADER = 20;
  private static final int IPV6_HEADER = 40;
  private static final int TCP_HEADER = 20;
  private static final int PROTOCOL_TCP = 6;
  private static final int WINDOW = 65535;

  /** The section header, naming the application that wrote it. */
  static byte[] sectionHeader(String application) {
    Options options = new Options().string(4, application); // shb_userappl
    ByteBuffer body = le(16 + options.size());
    body.putInt(BYTE_ORDER_MAGIC);
    body.putShort((short) 1).putShort((short) 0);
    body.putLong(-1L); // section length unknown: the capture is streamed
    body.put(options.bytes());
    return block(SECTION_HEADER, body.array());
  }

  /** The one interface every packet is on: raw IP, microsecond timestamps, no snap length. */
  static byte[] interfaceDescription(String name, String description) {
    Options options =
        new Options().string(2, name).string(3, description); // if_name, if_description
    ByteBuffer body = le(8 + options.size());
    body.putShort((short) LINKTYPE_RAW).putShort((short) 0);
    body.putInt(0); // snaplen 0: no limit
    body.put(options.bytes());
    return block(INTERFACE_DESCRIPTION, body.array());
  }

  /** Name resolution: Wireshark shows [name] for [address]. */
  static byte[] nameResolution(InetAddress address, String name) {
    byte[] ip = address.getAddress();
    byte[] text = (name + "\0").getBytes(StandardCharsets.UTF_8);
    int length = ip.length + text.length;
    ByteBuffer body = le(4 + pad(length) + 4 + 4);
    body.putShort((short) (address instanceof Inet4Address ? 1 : 2)); // nrb_record_ipv4 / ipv6
    body.putShort((short) length);
    body.put(ip).put(text);
    body.position(4 + pad(length));
    body.putShort((short) 0).putShort((short) 0); // nrb_record_end
    body.putShort((short) 0).putShort((short) 0); // opt_endofopt
    return block(NAME_RESOLUTION, body.array());
  }

  /** One packet on interface 0 at [micros] since the epoch. */
  static byte[] enhancedPacket(long micros, byte[] packet) {
    ByteBuffer body = le(20 + pad(packet.length));
    body.putInt(0);
    body.putInt((int) (micros >>> 32)).putInt((int) micros);
    body.putInt(packet.length).putInt(packet.length);
    body.put(packet);
    return block(ENHANCED_PACKET, body.array());
  }

  /** An IP packet carrying one TCP segment of [payload]'s [length] bytes from [offset]. */
  static byte[] tcp(
      InetAddress source,
      int sourcePort,
      InetAddress destination,
      int destinationPort,
      long seq,
      long ack,
      int flags,
      byte[] payload,
      int offset,
      int length) {
    ByteBuffer segment = ByteBuffer.allocate(TCP_HEADER + length).order(ByteOrder.BIG_ENDIAN);
    segment.putShort((short) sourcePort).putShort((short) destinationPort);
    segment.putInt((int) seq).putInt((int) ack);
    segment.put((byte) ((TCP_HEADER / 4) << 4)).put((byte) flags);
    segment.putShort((short) WINDOW);
    segment.putShort((short) 0); // checksum, below
    segment.putShort((short) 0); // urgent pointer
    if (length > 0) segment.put(payload, offset, length);
    byte[] tcp = segment.array();
    int checksum = checksum(pseudoHeader(source, destination, tcp.length), tcp);
    tcp[16] = (byte) (checksum >> 8);
    tcp[17] = (byte) checksum;
    return source instanceof Inet6Address
        ? ipv6(source, destination, tcp)
        : ipv4(source, destination, tcp);
  }

  private static byte[] ipv4(InetAddress source, InetAddress destination, byte[] payload) {
    ByteBuffer packet =
        ByteBuffer.allocate(IPV4_HEADER + payload.length).order(ByteOrder.BIG_ENDIAN);
    packet.put((byte) 0x45).put((byte) 0);
    packet.putShort((short) (IPV4_HEADER + payload.length));
    packet.putShort((short) 0).putShort((short) 0x4000); // id 0, don't fragment
    packet.put((byte) 64).put((byte) PROTOCOL_TCP);
    packet.putShort((short) 0); // checksum, below
    packet.put(source.getAddress()).put(destination.getAddress());
    packet.put(payload);
    byte[] bytes = packet.array();
    int checksum = checksum(new byte[0], java.util.Arrays.copyOf(bytes, IPV4_HEADER));
    bytes[10] = (byte) (checksum >> 8);
    bytes[11] = (byte) checksum;
    return bytes;
  }

  private static byte[] ipv6(InetAddress source, InetAddress destination, byte[] payload) {
    ByteBuffer packet =
        ByteBuffer.allocate(IPV6_HEADER + payload.length).order(ByteOrder.BIG_ENDIAN);
    packet.putInt(6 << 28);
    packet.putShort((short) payload.length);
    packet.put((byte) PROTOCOL_TCP).put((byte) 64);
    packet.put(source.getAddress()).put(destination.getAddress());
    packet.put(payload);
    return packet.array();
  }

  private static byte[] pseudoHeader(InetAddress source, InetAddress destination, int length) {
    byte[] s = source.getAddress();
    byte[] d = destination.getAddress();
    ByteBuffer header =
        ByteBuffer.allocate(s.length + d.length + (s.length == 4 ? 4 : 8))
            .order(ByteOrder.BIG_ENDIAN);
    header.put(s).put(d);
    if (s.length == 4) {
      header.put((byte) 0).put((byte) PROTOCOL_TCP).putShort((short) length);
    } else {
      header.putInt(length).putInt(PROTOCOL_TCP);
    }
    return header.array();
  }

  /** The Internet checksum (RFC 1071) of [a] then [b]; [a] is of even length. */
  static int checksum(byte[] a, byte[] b) {
    long sum = 0;
    for (byte[] part : new byte[][] {a, b}) {
      for (int i = 0; i < part.length; i += 2) {
        int hi = part[i] & 0xff;
        int lo = i + 1 < part.length ? part[i + 1] & 0xff : 0;
        sum += (hi << 8) | lo;
      }
    }
    while ((sum >> 16) != 0) sum = (sum & 0xffff) + (sum >> 16);
    return (int) (~sum & 0xffff);
  }

  private static byte[] block(int type, byte[] body) {
    int total = 12 + body.length;
    ByteBuffer block = le(total);
    block.putInt(type).putInt(total).put(body).putInt(total);
    return block.array();
  }

  private static ByteBuffer le(int size) {
    return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
  }

  static int pad(int length) {
    return (length + 3) & ~3;
  }

  /** A block's options, each padded to 4 bytes, ended by {@code opt_endofopt}. */
  private static final class Options {
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    Options string(int code, String value) {
      if (value == null) return this;
      byte[] text = value.getBytes(StandardCharsets.UTF_8);
      ByteBuffer option = le(4 + pad(text.length));
      option.putShort((short) code).putShort((short) text.length).put(text);
      out.writeBytes(option.array());
      return this;
    }

    int size() {
      return out.size() + 4;
    }

    byte[] bytes() {
      ByteArrayOutputStream all = new ByteArrayOutputStream();
      all.writeBytes(out.toByteArray());
      all.writeBytes(new byte[4]); // opt_endofopt
      return all.toByteArray();
    }
  }
}
