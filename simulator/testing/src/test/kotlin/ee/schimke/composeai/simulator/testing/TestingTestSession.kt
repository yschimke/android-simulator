package ee.schimke.composeai.simulator.testing

import de.infix.testBalloon.framework.core.TestSession
import de.infix.testBalloon.framework.core.testScope

/**
 * The module's TestBalloon settings: its tests wait on real processes and sockets, so none runs in
 * a coroutine `TestScope`, which fails a test after 60 seconds and skips delays.
 */
class TestingTestSession :
  TestSession(testConfig = DefaultConfiguration.testScope(isEnabled = false))
