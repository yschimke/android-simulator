package ee.schimke.composeai.simulator.shadows;

import android.net.Credentials;
import android.net.LocalSocketAddress;
import ee.schimke.composeai.simulator.LocalSockets;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketOptions;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.util.HashMap;
import java.util.Map;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;

/**
 * What is under {@code LocalSocket} and {@code LocalServerSocket}, on the host's sockets ({@link
 * LocalSockets}): the platform's makes system calls Robolectric does not have, so a server on a
 * local socket failed to start. A read timeout and passing file descriptors are not supported.
 * Added to the shadow map by name, by {@link SimulatorSandbox}.
 */
@Implements(className = "android.net.LocalSocketImpl", isInAndroidSdk = false)
public class SimulatorShadowLocalSocketImpl {

  private volatile SocketChannel channel;
  private volatile LocalSockets.Server server;
  private volatile LocalSocketAddress bound;
  private volatile FileDescriptor descriptor;
  private final Map<Integer, Object> options = new HashMap<>();

  @Implementation
  protected void create(int type) {}

  @Implementation
  protected void close() throws IOException {
    if (channel != null) channel.close();
    if (server != null) server.close();
  }

  @Implementation
  protected void connect(LocalSocketAddress address, int timeout) throws IOException {
    channel = LocalSockets.connect(address);
  }

  @Implementation
  protected void bind(LocalSocketAddress address) {
    bound = address;
  }

  @Implementation
  protected void listen(int backlog) throws IOException {
    if (bound == null) throw new IOException("not bound");
    server = LocalSockets.listen(bound);
  }

  @Implementation
  protected void accept(@ClassName("android.net.LocalSocketImpl") Object accepted)
      throws IOException {
    LocalSockets.Server listening = server;
    if (listening == null) throw new IOException("socket not created");
    SimulatorShadowLocalSocketImpl shadow = Shadow.extract(accepted);
    shadow.channel = listening.accept();
  }

  private SocketChannel connected() throws IOException {
    SocketChannel connected = channel;
    if (connected == null) throw new IOException("socket not created");
    return connected;
  }

  @Implementation
  protected InputStream getInputStream() throws IOException {
    return Channels.newInputStream(connected());
  }

  @Implementation
  protected OutputStream getOutputStream() throws IOException {
    return Channels.newOutputStream(connected());
  }

  @Implementation
  protected int available() throws IOException {
    connected();
    return 0;
  }

  @Implementation
  protected void shutdownInput() throws IOException {
    connected().shutdownInput();
  }

  @Implementation
  protected void shutdownOutput() throws IOException {
    connected().shutdownOutput();
  }

  @Implementation
  protected synchronized FileDescriptor getFileDescriptor() {
    if (descriptor == null && channel != null) descriptor = LocalSockets.descriptor(channel);
    return descriptor;
  }

  @Implementation
  protected Object getOption(int option) {
    Object value = options.get(option);
    if (value != null) return value;
    return option == SocketOptions.SO_RCVBUF || option == SocketOptions.SO_SNDBUF ? 212_992 : 0;
  }

  @Implementation
  protected void setOption(int option, Object value) {
    options.put(option, value);
  }

  /** Whoever connects is this user on the host, the shell on a device. */
  @Implementation
  protected Credentials getPeerCredentials() {
    return new Credentials(0, 2000, 2000);
  }

  @Implementation
  protected LocalSocketAddress getSockAddress() {
    return bound;
  }
}
