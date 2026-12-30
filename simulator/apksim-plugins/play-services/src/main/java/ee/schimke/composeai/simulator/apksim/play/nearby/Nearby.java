package ee.schimke.composeai.simulator.apksim.play.nearby;

import android.app.Application;
import android.content.ComponentName;
import android.os.IBinder;
import dev.apksim.plugin.PluginContext;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsPackages;
import ee.schimke.composeai.simulator.apksim.play.gms.PlayServices;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

/**
 * Nearby Connections: answers {@code play-services-nearby} with made-up phones, which the {@code nearby} command brings
 * near and acts for. Nothing uses a radio or the network.
 */
public final class Nearby {
  private static final String ACTION = "com.google.android.gms.nearby.connection.service.START";
  private static final ComponentName COMPONENT =
      new ComponentName(GmsPackages.GMS, "com.google.android.gms.nearby.connection.service.NearbyConnectionsAndroidService");
  private static final String USAGE = "usage: nearby | nearby add [id=ID] [service=ID] NAME | nearby remove PHONE | nearby connect PHONE | nearby accept|reject PHONE"
      + " | nearby disconnect PHONE | nearby answer accept|reject|ask | nearby send PHONE TEXT | nearby send-bytes PHONE BASE64 | nearby send-file PHONE PATH"
      + " | nearby send-stream PHONE TEXT | nearby transfer ok|fail | nearby fail ok|CODE (PHONE is a phone's id or name)";

  static final List<NearbyPhone> phones = new ArrayList<>();
  static final NearbyPayloads PAYLOADS = new NearbyPayloads();
  /** The service ids the app advertises and looks for; null while it does not. */
  static String advertised;
  static String discovered;
  static String advertisedAs;
  static IBinder incoming;  // the app's ConnectionLifecycleCallback for who asks it
  static IBinder discovery;
  static String strategy;
  /** What the phones say to a connection: accept, reject or ask, which leaves it to the command. */
  static String answer = "accept";
  /** The code with which the app's next requests fail, 0 for none. */
  static int failure;
  private static int made;

  private Nearby() {}

  public static void install(PluginContext context) {
    Application app = context.application();
    reset();
    GmsPackages.install(app, COMPONENT, ACTION);
    PlayServices.serve("nearby", COMPONENT, i -> i != null && ACTION.equals(i.getAction()), i -> new NearbyConnections(app));
    PlayServices.command("nearby", Nearby::command);
  }

  /** The app and its listeners are gone, or go. */
  public static synchronized void reset() {
    stopAll();
    phones.clear();
    PAYLOADS.reset();
    answer = "accept";
    failure = 0;
    made = 0;
  }

  /** As stopAllEndpoints: the app hears nothing of what it does itself. */
  static void stopAll() {
    advertised = null;
    advertisedAs = null;
    incoming = null;
    discovered = null;
    discovery = null;
    strategy = null;
    for (NearbyPhone p : phones) {
      p.apart();
      p.found = false;
      p.known = false;
    }
  }

  static NearbyPhone phone(String id) {
    for (NearbyPhone p : phones) {
      if (p.id.equals(id)) return p;
    }
    return null;
  }

  /** The phone whose id or name {@code words} begin with, the longest such name; null for none. */
  private static NearbyPhone named(String words) {
    NearbyPhone best = null;
    int length = 0;
    for (NearbyPhone p : phones) {
      for (String called : new String[] {p.id, p.name}) {
        if (called.length() > length && (words + " ").regionMatches(true, 0, called + " ", 0, called.length() + 1)) {
          best = p;
          length = called.length();
        }
      }
    }
    return best;
  }

  /** What stands after {@code phone}'s id or name. */
  private static String after(NearbyPhone phone, String words) {
    String called = (words + " ").regionMatches(true, 0, phone.name + " ", 0, phone.name.length() + 1) ? phone.name : phone.id;
    return words.substring(Math.min(words.length(), called.length() + 1));
  }

  private static synchronized String command(String[] a) {
    if (a.length == 1) return state();
    if (a.length == 2) return USAGE;
    String rest = String.join(" ", Arrays.asList(a).subList(2, a.length));
    switch (a[1]) {
      case "add" -> {
        String id = null;
        String service = null;
        int i = 2;
        for (; i < a.length; i++) {
          if (id == null && a[i].startsWith("id=")) id = a[i].substring("id=".length());
          else if (service == null && a[i].startsWith("service=")) service = a[i].substring("service=".length());
          else break;
        }
        String name = String.join(" ", Arrays.asList(a).subList(i, a.length)).strip();
        if (name.isEmpty() || (id != null && id.isEmpty())) return USAGE;
        if (id != null && phone(id) != null) return "error: there is a " + id;
        if (phones.stream().anyMatch(p -> p.name.equalsIgnoreCase(name))) return "error: there is a " + name;
        while (id == null || phone(id) != null) id = "NB" + (char) ('A' + made / 10 % 26) + made++ % 10;
        NearbyPhone p = new NearbyPhone(id, name, service);
        phones.add(p);
        NearbyConnections.find(p);
        return "ok " + p.id;
      }
      case "answer" -> {
        if (!List.of("accept", "reject", "ask").contains(rest)) return USAGE;
        answer = rest;
        return "ok";
      }
      case "transfer" -> {
        if (!rest.equals("ok") && !rest.equals("fail")) return USAGE;
        PAYLOADS.fail(rest.equals("fail"));
        return "ok";
      }
      case "fail" -> {
        if (!rest.equals("ok") && !rest.matches("[1-9][0-9]{0,4}")) return USAGE;
        failure = rest.equals("ok") ? 0 : Integer.parseInt(rest);
        return "ok";
      }
      case "remove", "connect", "accept", "reject", "disconnect", "send", "send-bytes", "send-file", "send-stream" -> {}
      default -> {
        return USAGE;
      }
    }
    NearbyPhone p = named(rest);
    if (p == null) return "error: no phone " + rest;
    String more = after(p, rest);
    return a[1].startsWith("send") ? send(a[1], p, more) : more.isEmpty() ? act(a[1], p) : "error: no phone " + rest;
  }

  private static String act(String verb, NearbyPhone p) {
    switch (verb) {
      case "remove" -> {
        NearbyConnections.lose(p);
        phones.remove(p);
      }
      case "connect" -> {
        if (advertised == null) return "error: the app does not advertise";
        if (p.service != null && !p.service.equals(advertised)) return "error: the app advertises " + advertised;
        if (p.lifecycle != null) return "error: " + p;
        NearbyConnections.initiate(p, incoming, true);
      }
      case "accept", "reject" -> {
        if (!p.pending() || p.accepted) return "error: " + p + (p.accepted ? ", which it has accepted" : "");
        if (verb.equals("reject")) {
          NearbyConnections.refuse(p);
        } else {
          p.accepted = true;
          NearbyConnections.settle(p);
        }
      }
      default -> {
        if (!p.connected) return "error: " + p;
        NearbyConnections.disconnect(p);
      }
    }
    return "ok";
  }

  private static String send(String verb, NearbyPhone p, String what) {
    if (what.isEmpty()) return USAGE;
    if (!p.connected) return "error: " + p;
    byte[] text = what.getBytes(StandardCharsets.UTF_8);
    try {
      switch (verb) {
        case "send" -> PAYLOADS.bytes(p, text);
        case "send-bytes" -> PAYLOADS.bytes(p, Base64.getDecoder().decode(what));
        case "send-stream" -> PAYLOADS.stream(p, text);
        default -> {
          Path file = Path.of(what);
          if (!Files.isRegularFile(file)) return "error: no file " + what;
          PAYLOADS.file(p, file);
        }
      }
    } catch (IllegalArgumentException | IOException e) {
      return "error: " + e.getMessage();
    }
    return "ok";
  }

  private static String state() {
    StringBuilder out = new StringBuilder("advertising=").append(advertised == null ? "none" : advertised + " as=\"" + advertisedAs + "\"");
    out.append(" discovering=").append(discovered == null ? "none" : discovered);
    out.append(" phones=").append(phones).append(" answer=").append(answer);
    if (PAYLOADS.fails()) out.append(" transfer=fail");
    if (failure != 0) out.append(" fail=").append(failure);
    return out.append(" sent=").append(PAYLOADS.sent()).toString();
  }
}
