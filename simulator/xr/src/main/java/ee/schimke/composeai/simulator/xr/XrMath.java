package ee.schimke.composeai.simulator.xr;

/**
 * Pure-JVM 3D math and perspective camera projection for the Full Space XR compositor and runtime.
 *
 * <p>Follows OpenXR / Jetpack XR's right-handed coordinate convention: {@code +X} right, {@code +Y}
 * up, {@code -Z} forward. No Android dependencies so geometry, pose composition, ray-plane
 * intersections, and perspective projection run directly under plain JVM unit tests.
 */
public final class XrMath {

  private XrMath() {}

  /** Immutable 3D vector in meters. */
  public static final class Vec3 {
    public static final Vec3 ZERO = new Vec3(0f, 0f, 0f);
    public static final Vec3 ONE = new Vec3(1f, 1f, 1f);
    public static final Vec3 UP = new Vec3(0f, 1f, 0f);
    public static final Vec3 FORWARD = new Vec3(0f, 0f, -1f);

    public final float x;
    public final float y;
    public final float z;

    public Vec3(float x, float y, float z) {
      this.x = x;
      this.y = y;
      this.z = z;
    }

    public Vec3 add(Vec3 o) {
      return new Vec3(x + o.x, y + o.y, z + o.z);
    }

    public Vec3 sub(Vec3 o) {
      return new Vec3(x - o.x, y - o.y, z - o.z);
    }

    public Vec3 scale(float s) {
      return new Vec3(x * s, y * s, z * s);
    }

    public Vec3 mul(Vec3 o) {
      return new Vec3(x * o.x, y * o.y, z * o.z);
    }

    public float dot(Vec3 o) {
      return x * o.x + y * o.y + z * o.z;
    }

    public Vec3 cross(Vec3 o) {
      return new Vec3(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x);
    }

    public float lengthSquared() {
      return x * x + y * y + z * z;
    }

    public float length() {
      return (float) Math.sqrt(lengthSquared());
    }

    public Vec3 normalized() {
      float len = length();
      return len > 1e-6f ? new Vec3(x / len, y / len, z / len) : ZERO;
    }

    public float distanceTo(Vec3 o) {
      return sub(o).length();
    }

    @Override
    public String toString() {
      return String.format(java.util.Locale.ROOT, "(%.3f, %.3f, %.3f)", x, y, z);
    }
  }

  /** Immutable unit quaternion representing a 3D rotation. */
  public static final class Quat {
    public static final Quat IDENTITY = new Quat(0f, 0f, 0f, 1f);

    public final float x;
    public final float y;
    public final float z;
    public final float w;

    public Quat(float x, float y, float z, float w) {
      this.x = x;
      this.y = y;
      this.z = z;
      this.w = w;
    }

    public Quat normalized() {
      float len = (float) Math.sqrt(x * x + y * y + z * z + w * w);
      return len > 1e-6f ? new Quat(x / len, y / len, z / len, w / len) : IDENTITY;
    }

    public Quat inverse() {
      float normSq = x * x + y * y + z * z + w * w;
      if (normSq <= 1e-12f) return IDENTITY;
      return new Quat(-x / normSq, -y / normSq, -z / normSq, w / normSq);
    }

    public Quat mul(Quat o) {
      return new Quat(
              w * o.x + x * o.w + y * o.z - z * o.y,
              w * o.y - x * o.z + y * o.w + z * o.x,
              w * o.z + x * o.y - y * o.x + z * o.w,
              w * o.w - x * o.x - y * o.y - z * o.z)
          .normalized();
    }

    public Vec3 rotate(Vec3 v) {
      // q * (v, 0) * q^-1 using the expanded cross-product form.
      float tx = 2f * (y * v.z - z * v.y);
      float ty = 2f * (z * v.x - x * v.z);
      float tz = 2f * (x * v.y - y * v.x);
      return new Vec3(
          v.x + w * tx + (y * tz - z * ty),
          v.y + w * ty + (z * tx - x * tz),
          v.z + w * tz + (x * ty - y * tx));
    }

    public static Quat fromAxisAngle(Vec3 axis, float radians) {
      Vec3 n = axis.normalized();
      float half = radians * 0.5f;
      float s = (float) Math.sin(half);
      float c = (float) Math.cos(half);
      return new Quat(n.x * s, n.y * s, n.z * s, c).normalized();
    }

    /** Yaw around {@code +Y} followed by pitch around local {@code +X}, both in degrees. */
    public static Quat fromYawPitchDegrees(float yawDeg, float pitchDeg) {
      Quat qYaw = fromAxisAngle(Vec3.UP, (float) Math.toRadians(yawDeg));
      Quat qPitch = fromAxisAngle(new Vec3(1f, 0f, 0f), (float) Math.toRadians(pitchDeg));
      return qYaw.mul(qPitch);
    }

    /** Yaw in degrees extracted from the rotated {@code -Z} forward axis. */
    public float yawDegrees() {
      Vec3 f = rotate(new Vec3(0f, 0f, -1f));
      return (float) Math.toDegrees(Math.atan2(-f.x, -f.z));
    }

    /** Pitch in degrees extracted from the rotated {@code -Z} forward axis. */
    public float pitchDegrees() {
      Vec3 f = rotate(new Vec3(0f, 0f, -1f));
      float clampedY = Math.max(-1f, Math.min(1f, f.y));
      return (float) Math.toDegrees(Math.asin(clampedY));
    }
  }

  /** Rigid 3D transform (translation + rotation). */
  public static final class Pose3d {
    public static final Pose3d IDENTITY = new Pose3d(Vec3.ZERO, Quat.IDENTITY);

    public final Vec3 pos;
    public final Quat rot;

    public Pose3d(Vec3 pos, Quat rot) {
      this.pos = pos != null ? pos : Vec3.ZERO;
      this.rot = rot != null ? rot.normalized() : Quat.IDENTITY;
    }

    /** Composes {@code this} (parent) with {@code child} in parent's frame. */
    public Pose3d compose(Pose3d child) {
      return new Pose3d(pos.add(rot.rotate(child.pos)), rot.mul(child.rot));
    }

    public Pose3d inverse() {
      Quat invRot = rot.inverse();
      Vec3 invPos = invRot.rotate(pos.scale(-1f));
      return new Pose3d(invPos, invRot);
    }

    public Vec3 transformPoint(Vec3 local) {
      return pos.add(rot.rotate(local));
    }

    public Vec3 transformVector(Vec3 local) {
      return rot.rotate(local);
    }
  }

  /** Projected 2D viewport point with camera-space depth ({@code depth > 0} is in front). */
  public static final class ProjectedPoint {
    public final float x;
    public final float y;
    public final float depth;

    public ProjectedPoint(float x, float y, float depth) {
      this.x = x;
      this.y = y;
      this.depth = depth;
    }
  }

  /**
   * Orbit pinhole camera looking at {@code target} from {@code (yawDeg, pitchDeg, distanceMeters)}.
   */
  public static final class OrbitCamera {
    public static final float NEAR_PLANE = 0.08f;

    public final Vec3 eye;
    public final Vec3 right;
    public final Vec3 up;
    public final Vec3 forward;
    public final float focalPx;
    public final float cx;
    public final float cy;

    public OrbitCamera(
        Vec3 target,
        float yawDeg,
        float pitchDeg,
        float distanceMeters,
        float verticalFovDeg,
        int viewportWidth,
        int viewportHeight) {
      float dist = Math.max(0.35f, distanceMeters);
      double yaw = Math.toRadians(yawDeg);
      double pitch = Math.toRadians(Math.max(-80f, Math.min(80f, pitchDeg)));
      float cosP = (float) Math.cos(pitch);
      float sinP = (float) Math.sin(pitch);
      float sinY = (float) Math.sin(yaw);
      float cosY = (float) Math.cos(yaw);

      // Orbit offset from target: yaw=0, pitch=0 places the camera at +Z looking toward -Z.
      Vec3 offset = new Vec3(dist * cosP * sinY, -dist * sinP, dist * cosP * cosY);
      this.eye = target.add(offset);
      this.forward = target.sub(eye).normalized();
      Vec3 r = forward.cross(Vec3.UP).normalized();
      this.right = r.lengthSquared() > 1e-6f ? r : new Vec3(1f, 0f, 0f);
      this.up = this.right.cross(this.forward).normalized();

      float halfFovRad = (float) Math.toRadians(Math.max(20f, Math.min(110f, verticalFovDeg)) * 0.5f);
      this.focalPx = (viewportHeight * 0.5f) / (float) Math.tan(halfFovRad);
      this.cx = viewportWidth * 0.5f;
      this.cy = viewportHeight * 0.5f;
    }

    /**
     * Projects a 3D world point to viewport pixel coordinates, or returns {@code null} if behind
     * the near clipping plane.
     */
    public ProjectedPoint project(Vec3 world) {
      Vec3 rel = world.sub(eye);
      float depth = rel.dot(forward);
      if (depth <= NEAR_PLANE) return null;
      float xCam = rel.dot(right);
      float yCam = rel.dot(up);
      float sx = cx + (xCam / depth) * focalPx;
      float sy = cy - (yCam / depth) * focalPx;
      return new ProjectedPoint(sx, sy, depth);
    }

    /** Signed distance along the camera's forward axis ({@code > 0} is in front of the eye). */
    public float depthOf(Vec3 world) {
      return world.sub(eye).dot(forward);
    }

    /**
     * Projects the 4 corners of a panel centered at {@code worldPose} with dimensions
     * {@code widthMeters} × {@code heightMeters} (scaled by {@code scale}).
     *
     * <p>Corner order matches Android {@code Matrix.setPolyToPoly}: top-left, top-right,
     * bottom-right, bottom-left — returned as {@code [x0, y0, x1, y1, x2, y2, x3, y3]}, or
     * {@code null} if any corner is behind the near plane.
     */
    public float[] projectPanelQuad(
        Pose3d worldPose, float widthMeters, float heightMeters, Vec3 scale) {
      float hw = Math.max(0.01f, widthMeters * Math.abs(scale.x)) * 0.5f;
      float hh = Math.max(0.01f, heightMeters * Math.abs(scale.y)) * 0.5f;
      Vec3[] localCorners = {
        new Vec3(-hw, hh, 0f), // top-left
        new Vec3(hw, hh, 0f), // top-right
        new Vec3(hw, -hh, 0f), // bottom-right
        new Vec3(-hw, -hh, 0f), // bottom-left
      };
      float[] dst = new float[8];
      for (int i = 0; i < 4; i++) {
        ProjectedPoint p = project(worldPose.transformPoint(localCorners[i]));
        if (p == null) return null;
        dst[i * 2] = p.x;
        dst[i * 2 + 1] = p.y;
      }
      return dst;
    }
  }

  /**
   * Intersects a ray {@code origin + t * direction} with a bounded plane centered at {@code
   * planePose} whose local normal is {@code +Y} (Jetpack XR / ARCore {@code Plane} convention:
   * plane lies in local XZ with extents {@code width} along X and {@code depth} along Z).
   *
   * @return ray distance {@code t > 0} on hit, or {@code -1f} on miss.
   */
  public static float intersectRayPlane(
      Vec3 rayOrigin, Vec3 rayDir, Pose3d planePose, float extentX, float extentZ) {
    Vec3 dir = rayDir.normalized();
    if (dir.lengthSquared() <= 1e-6f) return -1f;
    Vec3 normal = planePose.transformVector(Vec3.UP);
    float denom = normal.dot(dir);
    if (Math.abs(denom) < 1e-5f) return -1f;
    float t = planePose.pos.sub(rayOrigin).dot(normal) / denom;
    if (t <= 0f) return -1f;
    Vec3 hitWorld = rayOrigin.add(dir.scale(t));
    Vec3 hitLocal = planePose.inverse().transformPoint(hitWorld);
    if (Math.abs(hitLocal.x) <= extentX * 0.5f && Math.abs(hitLocal.z) <= extentZ * 0.5f) {
      return t;
    }
    return -1f;
  }
}
