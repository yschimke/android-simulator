package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;
import org.junit.Test;

public class AndroidCharsetsTest {

  @Test
  public void anUnderscoreIsAHyphen() {
    assertEquals(StandardCharsets.UTF_8, Charset.forName("UTF_8"));
    assertThrows(UnsupportedCharsetException.class, () -> Charset.forName("NOT_A_CHARSET"));
  }
}
