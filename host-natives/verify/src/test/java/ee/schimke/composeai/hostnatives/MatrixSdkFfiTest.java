package ee.schimke.composeai.hostnatives;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.matrix.rustcomponents.sdk.Matrix_sdk_ffiKt;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * The host libmatrix_sdk_ffi in Robolectric, as Element X starts it: {@code
 * org.matrix.rustsdk.Android.init(context)} through {@link System#loadLibrary} and JNI, then the
 * UniFFI bindings of the sdk-android release the recipe is built for, through JNA (from {@code
 * jna.library.path}, which the index sets to the build's directory). UniFFI checks its contract
 * version and every function's checksum against the library as each component initializes, so a
 * library built from another commit, or with other features, fails here.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE)
public class MatrixSdkFfiTest {
  @Test
  public void startsAsElementXDoesAndBindsEveryFunction() {
    org.matrix.rustsdk.Android.init(RuntimeEnvironment.getApplication());

    // Every UniFFI component the library carries: each checks its own functions' checksums.
    Matrix_sdk_ffiKt.uniffiEnsureInitialized();
    uniffi.matrix_sdk.Matrix_sdkKt.uniffiEnsureInitialized();
    uniffi.matrix_sdk_base.Matrix_sdk_baseKt.uniffiEnsureInitialized();
    uniffi.matrix_sdk_common.Matrix_sdk_commonKt.uniffiEnsureInitialized();
    uniffi.matrix_sdk_contentscanner.Matrix_sdk_contentscannerKt.uniffiEnsureInitialized();
    uniffi.matrix_sdk_crypto.Matrix_sdk_cryptoKt.uniffiEnsureInitialized();
    uniffi.matrix_sdk_sqlite.Matrix_sdk_sqliteKt.uniffiEnsureInitialized();
    uniffi.matrix_sdk_ui.Matrix_sdk_uiKt.uniffiEnsureInitialized();
    uniffi.ruma_events.Ruma_eventsKt.uniffiEnsureInitialized();

    // The commit the library was built from (vergen's short SHA): the recipe's.
    String sha = Matrix_sdk_ffiKt.sdkGitSha();
    String commit = System.getProperty("matrixSdkFfi.commit");
    assertTrue(sha + " is not " + commit, !sha.isEmpty() && commit.startsWith(sha));

    // Calls into Rust and back.
    assertTrue(Matrix_sdk_ffiKt.isRoomAliasFormatValid("#room:example.org"));
    assertFalse(Matrix_sdk_ffiKt.isRoomAliasFormatValid("room"));
    assertFalse(Matrix_sdk_ffiKt.genTransactionId().isEmpty());
  }
}
