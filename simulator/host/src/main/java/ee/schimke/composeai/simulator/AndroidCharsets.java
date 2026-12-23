package ee.schimke.composeai.simulator;

import java.nio.charset.Charset;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.UnsupportedCharsetException;
import java.nio.charset.spi.CharsetProvider;
import java.util.Collections;
import java.util.Iterator;

/**
 * Charset names Android's ICU takes and the JDK does not: it reads an underscore as a hyphen, so
 * {@code UTF_8} is {@code UTF-8} on a device. {@code AndroidJUnitRunner} asks for that name when it
 * writes its results. The JDK asks here only for a name it does not know itself.
 */
public final class AndroidCharsets extends CharsetProvider {

  @Override
  public Iterator<Charset> charsets() {
    return Collections.emptyIterator();
  }

  @Override
  public Charset charsetForName(String name) {
    if (name.indexOf('_') < 0) return null;
    try {
      return Charset.forName(name.replace('_', '-'));
    } catch (IllegalCharsetNameException | UnsupportedCharsetException e) {
      return null;
    }
  }
}
