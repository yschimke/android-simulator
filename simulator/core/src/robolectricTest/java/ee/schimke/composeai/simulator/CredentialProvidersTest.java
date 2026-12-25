package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.app.PendingIntent;
import android.app.slice.Slice;
import android.app.slice.SliceSpec;
import android.content.ComponentName;
import android.content.Intent;
import android.credentials.CreateCredentialRequest;
import android.credentials.CredentialOption;
import android.credentials.GetCredentialRequest;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.service.credentials.Action;
import android.service.credentials.BeginGetCredentialOption;
import android.service.credentials.BeginGetCredentialResponse;
import android.service.credentials.CredentialEntry;
import android.service.credentials.CredentialProviderService;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * Third-party credential providers, the parts that need no second app: how the system reads a
 * provider's begin answer and what it hands the provider's activity.
 */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35)
public class CredentialProvidersTest {

  private static final ComponentName VAULT =
      new ComponentName("com.example.vault", "com.example.vault.VaultService");

  private static Slice slice(PendingIntent action, String title, String subtitle) {
    Slice.Builder builder =
        new Slice.Builder(Uri.parse("credentials://entry"), new SliceSpec("type", 1))
            .addText("Passkey", null, Collections.singletonList(
                "androidx.credentials.provider.credentialEntry.SLICE_HINT_TYPE_DISPLAY_NAME"))
            .addText(title, null, Collections.singletonList(
                "androidx.credentials.provider.credentialEntry.SLICE_HINT_USER_NAME"));
    if (subtitle != null) {
      builder.addText(subtitle, null, Collections.singletonList(
          "androidx.credentials.provider.credentialEntry.SLICE_HINT_CREDENTIAL_TYPE_DISPLAY_NAME"));
    }
    return builder
        .addAction(
            action,
            new Slice.Builder(Uri.parse("credentials://action"), new SliceSpec("type", 1)).build(),
            null)
        .build();
  }

  @Test
  public void aBeginAnswerReadsAsCredentialEntriesThenUnlocks() {
    Application app = RuntimeEnvironment.getApplication();
    PendingIntent credential =
        PendingIntent.getActivity(app, 1, new Intent("get"), PendingIntent.FLAG_MUTABLE);
    PendingIntent unlock =
        PendingIntent.getActivity(app, 2, new Intent("unlock"), PendingIntent.FLAG_MUTABLE);
    BeginGetCredentialOption option =
        new BeginGetCredentialOption("0", Credentials.PUBLIC_KEY, new Bundle());
    BeginGetCredentialResponse response =
        new BeginGetCredentialResponse.Builder()
            .addCredentialEntry(
                new CredentialEntry(option, slice(credential, "alice@example.com", null)))
            .addAuthenticationAction(
                new Action(
                    new Slice.Builder(Uri.parse("credentials://unlock"), new SliceSpec("type", 1))
                        .addText("Vault", null, Collections.singletonList("TITLE"))
                        .addAction(
                            unlock,
                            new Slice.Builder(Uri.parse("credentials://a"), new SliceSpec("type", 1))
                                .build(),
                            null)
                        .build()))
            .build();

    List<CredentialProviders.Entry> entries = CredentialProviders.entries(VAULT, "Vault", response);
    assertEquals(2, entries.size());
    CredentialProviders.Entry first = entries.get(0);
    assertEquals("credential", first.kind);
    assertEquals("alice@example.com", first.title);
    assertEquals(Credentials.PUBLIC_KEY, first.type);
    assertEquals("0", first.optionId);
    assertSame(credential, first.pendingIntent);
    assertEquals("unlock", entries.get(1).kind);
    assertEquals("Vault", entries.get(1).title);
    assertSame(unlock, entries.get(1).pendingIntent);
  }

  @Test
  public void theProvidersActivityGetsTheWholeRequestAndTheCaller() {
    Application app = RuntimeEnvironment.getApplication();
    Bundle data = new Bundle();
    data.putString(Credentials.KEY_REQUEST_JSON, "{\"rp\":{\"id\":\"example.com\"}}");
    CreateCredentialRequest create =
        new CreateCredentialRequest.Builder(Credentials.PUBLIC_KEY, data, new Bundle()).build();
    Intent createFillIn = CredentialProviders.createFillIn(app, create);
    android.service.credentials.CreateCredentialRequest forProvider =
        createFillIn.getParcelableExtra(
            CredentialProviderService.EXTRA_CREATE_CREDENTIAL_REQUEST,
            android.service.credentials.CreateCredentialRequest.class);
    assertNotNull(forProvider);
    assertEquals(app.getPackageName(), forProvider.getCallingAppInfo().getPackageName());
    assertEquals(Credentials.PUBLIC_KEY, forProvider.getType());
    assertEquals(
        "{\"rp\":{\"id\":\"example.com\"}}",
        forProvider.getData().getString(Credentials.KEY_REQUEST_JSON));

    CredentialOption password =
        new CredentialOption.Builder(Credentials.PASSWORD, new Bundle(), new Bundle()).build();
    CredentialOption passkey =
        new CredentialOption.Builder(Credentials.PUBLIC_KEY, data, new Bundle()).build();
    GetCredentialRequest get =
        new GetCredentialRequest.Builder(new Bundle())
            .addCredentialOption(password)
            .addCredentialOption(passkey)
            .build();
    android.service.credentials.GetCredentialRequest getForProvider =
        CredentialProviders.getFillIn(app, get, "1")
            .getParcelableExtra(
                CredentialProviderService.EXTRA_GET_CREDENTIAL_REQUEST,
                android.service.credentials.GetCredentialRequest.class);
    assertEquals("Only the option the entry answers", 1, getForProvider.getCredentialOptions().size());
    assertEquals(Credentials.PUBLIC_KEY, getForProvider.getCredentialOptions().get(0).getType());
    assertEquals(app.getPackageName(), getForProvider.getCallingAppInfo().getPackageName());

    assertNotNull(
        CredentialProviders.unlockFillIn(app, get, VAULT)
            .getParcelableExtra(
                CredentialProviderService.EXTRA_BEGIN_GET_CREDENTIAL_REQUEST,
                android.service.credentials.BeginGetCredentialRequest.class));
  }

  @Test
  public void noProvidersWithoutOtherAppsOnTheDevice() {
    Application app = RuntimeEnvironment.getApplication();
    Settings.Secure.putString(
        app.getContentResolver(), CredentialProviders.SETTING, VAULT.flattenToString());
    assertTrue(CredentialProviders.enabled(app).isEmpty());
  }

  @Test
  public void theSystemCredentialManagerPackageIsInstalled() throws Exception {
    Application app = RuntimeEnvironment.getApplication();
    CredentialProviders.install(app);
    assertNotNull(app.getPackageManager().getPackageInfo(CredentialProviders.SYSTEM_UI_PACKAGE, 0));
  }

  @Test
  public void aProviderIsAskedOnlyForTheOptionsItMayAnswer() {
    Application app = RuntimeEnvironment.getApplication();
    ComponentName other = new ComponentName("com.example.other", "com.example.other.Service");
    CredentialOption anyone =
        new CredentialOption.Builder(Credentials.PASSWORD, new Bundle(), new Bundle()).build();
    CredentialOption onlyOther =
        new CredentialOption.Builder(Credentials.PUBLIC_KEY, new Bundle(), new Bundle())
            .addAllowedProvider(other)
            .build();
    CredentialOption system =
        new CredentialOption.Builder(Credentials.PUBLIC_KEY, new Bundle(), new Bundle())
            .setIsSystemProviderRequired(true)
            .build();
    GetCredentialRequest get =
        new GetCredentialRequest.Builder(new Bundle())
            .addCredentialOption(anyone)
            .addCredentialOption(onlyOther)
            .addCredentialOption(system)
            .build();
    android.service.credentials.BeginGetCredentialRequest forVault =
        CredentialProviders.beginGetFor(app, get, VAULT);
    assertEquals(1, forVault.getBeginGetCredentialOptions().size());
    assertEquals("0", forVault.getBeginGetCredentialOptions().get(0).getId());
    android.service.credentials.BeginGetCredentialRequest forOther =
        CredentialProviders.beginGetFor(app, get, other);
    assertEquals(2, forOther.getBeginGetCredentialOptions().size());
    assertEquals("1", forOther.getBeginGetCredentialOptions().get(1).getId());

    GetCredentialRequest systemOnly =
        new GetCredentialRequest.Builder(new Bundle()).addCredentialOption(system).build();
    assertNull(CredentialProviders.beginGetFor(app, systemOnly, VAULT));
  }
}
