package ee.schimke.composeai.simulator;

import java.util.Map;

/**
 * Whether a {@code <usb-device>} entry of an app's device filter resource matches a device, as the
 * platform's {@code DeviceFilter} decides: every attribute the entry gives must equal the device's,
 * and an entry with none matches every device. Numbers are decimal, or hex with {@code 0x}. Plain
 * Java, so it is tested without a sandbox.
 */
final class UsbFilters {

  static boolean matches(
      Map<String, String> filter,
      int vendorId,
      int productId,
      int deviceClass,
      int subclass,
      int protocol,
      String manufacturer,
      String product,
      String serial) {
    for (Map.Entry<String, String> attribute : filter.entrySet()) {
      String value = attribute.getValue();
      if (value == null) continue;
      switch (attribute.getKey()) {
        case "vendor-id":
          if (number(value) != vendorId) return false;
          break;
        case "product-id":
          if (number(value) != productId) return false;
          break;
        case "class":
          if (number(value) != deviceClass) return false;
          break;
        case "subclass":
          if (number(value) != subclass) return false;
          break;
        case "protocol":
          if (number(value) != protocol) return false;
          break;
        case "manufacturer-name":
          if (!value.equals(manufacturer)) return false;
          break;
        case "product-name":
          if (!value.equals(product)) return false;
          break;
        case "serial-number":
          if (!value.equals(serial)) return false;
          break;
        default:
          // Unknown attributes (interface-name, …) do not narrow the match.
          break;
      }
    }
    return true;
  }

  private static int number(String value) {
    String v = value.trim();
    if (v.startsWith("0x") || v.startsWith("0X")) return Integer.parseInt(v.substring(2), 16);
    return Integer.parseInt(v);
  }

  private UsbFilters() {}
}
