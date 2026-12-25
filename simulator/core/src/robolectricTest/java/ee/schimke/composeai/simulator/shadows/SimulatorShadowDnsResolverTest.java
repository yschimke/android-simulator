package ee.schimke.composeai.simulator.shadows;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.net.DnsResolver;
import android.os.CancellationSignal;
import ee.schimke.composeai.simulator.net.NetworkGate;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.annotation.Config;

/**
 * {@link SimulatorShadowDnsResolver} answers {@link DnsResolver#query} through {@link NetworkGate}'s
 * resolver seam, filters by record type, honors {@link CancellationSignal}, and dispatches on the
 * caller's executor.
 */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 34, shadows = {SimulatorShadowDnsResolver.class})
public class SimulatorShadowDnsResolverTest {

  @BeforeEach
  public void setUp() {
    NetworkGate.configure(true, 0, 0, Collections.emptyList());
    NetworkGate.configureLan(true, Collections.emptyMap());
  }

  @AfterEach
  public void tearDown() {
    NetworkGate.configure(true, 0, 0, Collections.emptyList());
    NetworkGate.configureLan(true, Collections.emptyMap());
  }

  @Test
  public void onlineQueryResolvesViaNetworkGateOnExecutor() {
    NetworkGate.configureLan(true, Map.of("service.lan", "192.168.1.42"));
    AtomicReference<List<InetAddress>> answer = new AtomicReference<>();
    AtomicInteger rcode = new AtomicInteger(-1);
    AtomicReference<DnsResolver.DnsException> error = new AtomicReference<>();
    AtomicBoolean ranOnExecutor = new AtomicBoolean();

    DnsResolver.getInstance()
        .query(
            null,
            "service.lan",
            DnsResolver.FLAG_EMPTY,
            command -> {
              ranOnExecutor.set(true);
              command.run();
            },
            null,
            new DnsResolver.Callback<List<InetAddress>>() {
              @Override
              public void onAnswer(List<InetAddress> addresses, int r) {
                answer.set(addresses);
                rcode.set(r);
              }

              @Override
              public void onError(DnsResolver.DnsException e) {
                error.set(e);
              }
            });

    assertTrue(ranOnExecutor.get());
    assertNull(error.get());
    assertEquals(0, rcode.get());
    assertNotNull(answer.get());
    assertEquals(1, answer.get().size());
    assertEquals("192.168.1.42", answer.get().get(0).getHostAddress());
  }

  @Test
  public void offlineQueryReportsDnsException() {
    NetworkGate.configure(false, 0, 0, Collections.emptyList());
    AtomicReference<List<InetAddress>> answer = new AtomicReference<>();
    AtomicReference<DnsResolver.DnsException> error = new AtomicReference<>();

    DnsResolver.getInstance()
        .query(
            null,
            "example.com",
            DnsResolver.FLAG_EMPTY,
            Runnable::run,
            null,
            new DnsResolver.Callback<List<InetAddress>>() {
              @Override
              public void onAnswer(List<InetAddress> addresses, int r) {
                answer.set(addresses);
              }

              @Override
              public void onError(DnsResolver.DnsException e) {
                error.set(e);
              }
            });

    assertNull(answer.get());
    assertNotNull(error.get());
    assertEquals(DnsResolver.ERROR_SYSTEM, error.get().code);
    assertTrue(error.get().getCause() instanceof UnknownHostException);
  }

  @Test
  public void blockedHostReportsDnsException() {
    NetworkGate.configure(true, 0, 0, List.of("blocked.example"));
    AtomicReference<List<InetAddress>> answer = new AtomicReference<>();
    AtomicReference<DnsResolver.DnsException> error = new AtomicReference<>();

    DnsResolver.getInstance()
        .query(
            null,
            "blocked.example",
            DnsResolver.FLAG_EMPTY,
            Runnable::run,
            null,
            new DnsResolver.Callback<List<InetAddress>>() {
              @Override
              public void onAnswer(List<InetAddress> addresses, int r) {
                answer.set(addresses);
              }

              @Override
              public void onError(DnsResolver.DnsException e) {
                error.set(e);
              }
            });

    assertNull(answer.get());
    assertNotNull(error.get());
    assertEquals(DnsResolver.ERROR_SYSTEM, error.get().code);
    assertTrue(error.get().getCause() instanceof UnknownHostException);
  }

  @Test
  public void typeFilterSelectsOnlyMatchingAddressFamily() {
    AtomicReference<List<InetAddress>> v4ForV4 = new AtomicReference<>();
    AtomicReference<List<InetAddress>> v6ForV4 = new AtomicReference<>();
    AtomicReference<List<InetAddress>> v6ForV6 = new AtomicReference<>();
    AtomicReference<List<InetAddress>> v4ForV6 = new AtomicReference<>();

    DnsResolver resolver = DnsResolver.getInstance();
    resolver.query(
        null,
        "127.0.0.1",
        DnsResolver.TYPE_A,
        DnsResolver.FLAG_EMPTY,
        Runnable::run,
        null,
        capturing(v4ForV4));
    resolver.query(
        null,
        "127.0.0.1",
        DnsResolver.TYPE_AAAA,
        DnsResolver.FLAG_EMPTY,
        Runnable::run,
        null,
        capturing(v6ForV4));
    resolver.query(
        null,
        "::1",
        DnsResolver.TYPE_AAAA,
        DnsResolver.FLAG_EMPTY,
        Runnable::run,
        null,
        capturing(v6ForV6));
    resolver.query(
        null,
        "::1",
        DnsResolver.TYPE_A,
        DnsResolver.FLAG_EMPTY,
        Runnable::run,
        null,
        capturing(v4ForV6));

    assertEquals(1, v4ForV4.get().size());
    assertTrue(v4ForV4.get().get(0) instanceof Inet4Address);
    assertTrue(v6ForV4.get().isEmpty());

    assertEquals(1, v6ForV6.get().size());
    assertTrue(v6ForV6.get().get(0) instanceof Inet6Address);
    assertTrue(v4ForV6.get().isEmpty());
  }

  @Test
  public void canceledSignalSkipsCallbackBeforeAndAfterDispatch() {
    CancellationSignal alreadyCanceled = new CancellationSignal();
    alreadyCanceled.cancel();
    AtomicBoolean called = new AtomicBoolean();
    AtomicBoolean executed = new AtomicBoolean();

    DnsResolver.getInstance()
        .query(
            null,
            "127.0.0.1",
            DnsResolver.FLAG_EMPTY,
            command -> {
              executed.set(true);
              command.run();
            },
            alreadyCanceled,
            new DnsResolver.Callback<List<InetAddress>>() {
              @Override
              public void onAnswer(List<InetAddress> addresses, int r) {
                called.set(true);
              }

              @Override
              public void onError(DnsResolver.DnsException e) {
                called.set(true);
              }
            });

    assertFalse(executed.get());
    assertFalse(called.get());

    // Cancel after queuing on the executor, before the runnable executes.
    CancellationSignal deferredCancel = new CancellationSignal();
    List<Runnable> queued = new ArrayList<>();
    DnsResolver.getInstance()
        .query(
            null,
            "127.0.0.1",
            DnsResolver.TYPE_A,
            DnsResolver.FLAG_EMPTY,
            queued::add,
            deferredCancel,
            new DnsResolver.Callback<List<InetAddress>>() {
              @Override
              public void onAnswer(List<InetAddress> addresses, int r) {
                called.set(true);
              }

              @Override
              public void onError(DnsResolver.DnsException e) {
                called.set(true);
              }
            });

    assertEquals(1, queued.size());
    deferredCancel.cancel();
    queued.get(0).run();
    assertFalse(called.get());
  }

  private static DnsResolver.Callback<List<InetAddress>> capturing(
      AtomicReference<List<InetAddress>> out) {
    return new DnsResolver.Callback<List<InetAddress>>() {
      @Override
      public void onAnswer(List<InetAddress> addresses, int rcode) {
        assertEquals(0, rcode);
        out.set(addresses);
      }

      @Override
      public void onError(DnsResolver.DnsException e) {
        throw new AssertionError("unexpected error", e);
      }
    };
  }
}
