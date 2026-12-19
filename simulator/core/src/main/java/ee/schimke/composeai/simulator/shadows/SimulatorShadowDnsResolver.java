package ee.schimke.composeai.simulator.shadows;

import android.net.DnsResolver;
import android.net.Network;
import android.os.Build;
import android.os.CancellationSignal;
import ee.schimke.composeai.simulator.net.NetworkGate;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executor;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * {@link DnsResolver} shadow backed by {@link NetworkGate#resolveAll(String)} (and {@link
 * InetAddress#getAllByName(String)}). Without this shadow, Robolectric's unshadowed {@code
 * DnsResolver} never invokes {@link DnsResolver.Callback}, leaving OkHttp 5's {@code AndroidDns}
 * hung indefinitely at {@code dnsStart}. Added to the shadow map by {@code SimulatorSandbox}.
 */
@Implements(value = DnsResolver.class, minSdk = Build.VERSION_CODES.Q)
public class SimulatorShadowDnsResolver {

  @Implementation
  protected void query(
      Network network,
      String domain,
      int flags,
      Executor executor,
      CancellationSignal cancellationSignal,
      DnsResolver.Callback<? super List<InetAddress>> callback) {
    resolve(domain, 0, executor, cancellationSignal, callback);
  }

  @Implementation
  protected void query(
      Network network,
      String domain,
      int nsType,
      int flags,
      Executor executor,
      CancellationSignal cancellationSignal,
      DnsResolver.Callback<? super List<InetAddress>> callback) {
    resolve(domain, nsType, executor, cancellationSignal, callback);
  }

  private static void resolve(
      String domain,
      int nsType,
      Executor executor,
      CancellationSignal cancellationSignal,
      DnsResolver.Callback<? super List<InetAddress>> callback) {
    Objects.requireNonNull(domain, "domain");
    Objects.requireNonNull(executor, "executor");
    Objects.requireNonNull(callback, "callback");
    if (cancellationSignal != null && cancellationSignal.isCanceled()) {
      return;
    }
    executor.execute(
        () -> {
          if (cancellationSignal != null && cancellationSignal.isCanceled()) {
            return;
          }
          try {
            InetAddress[] resolved = NetworkGate.resolveAll(domain);
            List<InetAddress> filtered = filterByType(resolved, nsType);
            if (cancellationSignal != null && cancellationSignal.isCanceled()) {
              return;
            }
            callback.onAnswer(filtered, 0);
          } catch (UnknownHostException e) {
            if (cancellationSignal != null && cancellationSignal.isCanceled()) {
              return;
            }
            callback.onError(new DnsResolver.DnsException(DnsResolver.ERROR_SYSTEM, e));
          }
        });
  }

  private static List<InetAddress> filterByType(InetAddress[] addresses, int nsType) {
    List<InetAddress> result = new ArrayList<>(addresses.length);
    for (InetAddress address : addresses) {
      if (nsType == DnsResolver.TYPE_A) {
        if (address instanceof Inet4Address) {
          result.add(address);
        }
      } else if (nsType == DnsResolver.TYPE_AAAA) {
        if (address instanceof Inet6Address) {
          result.add(address);
        }
      } else {
        result.add(address);
      }
    }
    return Collections.unmodifiableList(result);
  }
}
