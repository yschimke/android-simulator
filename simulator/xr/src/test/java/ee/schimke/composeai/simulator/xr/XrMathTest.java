package ee.schimke.composeai.simulator.xr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class XrMathTest {

  private static final float EPS = 1e-4f;

  @Test
  public void poseComposeAndInverseRoundTrip() {
    XrMath.Pose3d parent =
        new XrMath.Pose3d(
            new XrMath.Vec3(1.2f, -0.4f, -2.0f), XrMath.Quat.fromYawPitchDegrees(35f, -15f));
    XrMath.Pose3d child =
        new XrMath.Pose3d(
            new XrMath.Vec3(-0.3f, 0.5f, 0.25f), XrMath.Quat.fromYawPitchDegrees(-20f, 10f));

    XrMath.Pose3d composed = parent.compose(child);
    XrMath.Pose3d roundTrip = parent.inverse().compose(composed);

    assertEquals(child.pos.x, roundTrip.pos.x, EPS);
    assertEquals(child.pos.y, roundTrip.pos.y, EPS);
    assertEquals(child.pos.z, roundTrip.pos.z, EPS);

    XrMath.Vec3 sample = new XrMath.Vec3(0.4f, -0.7f, 1.1f);
    XrMath.Vec3 a = composed.transformPoint(sample);
    XrMath.Vec3 b = parent.transformPoint(child.transformPoint(sample));
    assertEquals(a.x, b.x, EPS);
    assertEquals(a.y, b.y, EPS);
    assertEquals(a.z, b.z, EPS);
  }

  @Test
  public void orbitCameraProjectsOriginToViewportCenterAndRespectsYaw() {
    XrMath.OrbitCamera cam =
        new XrMath.OrbitCamera(XrMath.Vec3.ZERO, 0f, 0f, 1.6f, 56f, 2048, 1280);

    XrMath.ProjectedPoint center = cam.project(XrMath.Vec3.ZERO);
    assertNotNull(center);
    assertEquals(1024f, center.x, 0.1f);
    assertEquals(640f, center.y, 0.1f);
    assertEquals(1.6f, center.depth, EPS);

    // Point behind the camera returns null.
    assertNull(cam.project(new XrMath.Vec3(0f, 0f, 2.5f)));

    // A point to the right (+X) projects right of center, and +Y projects above center (smaller sy).
    XrMath.ProjectedPoint topRight = cam.project(new XrMath.Vec3(0.5f, 0.3f, 0f));
    assertNotNull(topRight);
    assertTrue(topRight.x > 1024f);
    assertTrue(topRight.y < 640f);
  }

  @Test
  public void projectPanelQuadShowsPerspectiveForeshorteningWhenRotated() {
    XrMath.OrbitCamera cam =
        new XrMath.OrbitCamera(XrMath.Vec3.ZERO, 0f, 0f, 1.6f, 56f, 2048, 1280);
    // Rotate panel 30 deg around +Y so its right edge (+X) moves away (-Z) and left edge moves closer (+Z).
    XrMath.Pose3d tilted =
        new XrMath.Pose3d(XrMath.Vec3.ZERO, XrMath.Quat.fromYawPitchDegrees(30f, 0f));
    float[] quad = cam.projectPanelQuad(tilted, 0.8f, 0.5f, XrMath.Vec3.ONE);
    assertNotNull(quad);
    float leftHeight = quad[7] - quad[1];
    float rightHeight = quad[5] - quad[3];
    assertTrue("Left edge closer to eye should appear taller", leftHeight > rightHeight + 20f);
  }

  @Test
  public void intersectRayPlaneHitsWallAndMissesOutsideBounds() {
    // Front wall at z = -2.2m, normal +Z (local +Y rotated +90 deg around +X).
    XrMath.Pose3d frontWall =
        new XrMath.Pose3d(
            new XrMath.Vec3(0f, 0.2f, -2.2f),
            XrMath.Quat.fromAxisAngle(new XrMath.Vec3(1f, 0f, 0f), (float) (Math.PI * 0.5)));

    float hit =
        XrMath.intersectRayPlane(
            new XrMath.Vec3(0f, 0f, 1.5f), new XrMath.Vec3(0f, 0f, -1f), frontWall, 5.0f, 2.8f);
    assertEquals(3.7f, hit, 1e-3f);

    // Ray pointing away (+Z) misses.
    float behind =
        XrMath.intersectRayPlane(
            new XrMath.Vec3(0f, 0f, 1.5f), new XrMath.Vec3(0f, 0f, 1f), frontWall, 5.0f, 2.8f);
    assertTrue(behind < 0f);

    // Ray aimed way past the wall's 5m width misses.
    float miss =
        XrMath.intersectRayPlane(
            new XrMath.Vec3(10f, 0f, 1.5f), new XrMath.Vec3(0f, 0f, -1f), frontWall, 5.0f, 2.8f);
    assertTrue(miss < 0f);
  }

  @Test
  public void yawPitchDegreesRoundTrip() {
    assertEquals(0f, XrMath.Quat.IDENTITY.yawDegrees(), EPS);
    assertEquals(0f, XrMath.Quat.IDENTITY.pitchDegrees(), EPS);

    float[][] cases = {
      {35f, -15f},
      {-120f, 40f},
      {90f, 0f},
      {0f, 30f},
      {-45f, -55f},
    };
    for (float[] c : cases) {
      XrMath.Quat q = XrMath.Quat.fromYawPitchDegrees(c[0], c[1]);
      assertEquals(c[0], q.yawDegrees(), 1e-3f);
      assertEquals(c[1], q.pitchDegrees(), 1e-3f);
    }
  }
}
