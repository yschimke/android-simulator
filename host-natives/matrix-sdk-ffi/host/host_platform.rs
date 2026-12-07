//! Host build (android-simulator's host-natives/matrix-sdk-ffi): the JNI entry point the Android
//! build exports, `org.matrix.rustsdk.Android.init(Context)`, for an Android app's classes running
//! on a desktop JVM. On Android it hands the JavaVM and the Context to rustls-platform-verifier,
//! which reads the device's trust store through Java; off Android the SDK verifies TLS with its
//! own roots and needs neither, so this does nothing. Without it the app's call fails with an
//! UnsatisfiedLinkError, an Error its startup does not catch.

use std::ffi::c_void;

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_matrix_rustsdk_Android_init(
    _env: *mut c_void,
    _class: *mut c_void,
    _context: *mut c_void,
) {
}
