package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Collections;
import java.util.List;
import org.junit.Test;

public class BackupRulesTest {

  private static final List<String> NONE = Collections.emptyList();
  private static final List<String> ENCRYPTED =
      Collections.singletonList(BackupRules.CLIENT_SIDE_ENCRYPTION);

  @Test
  public void withoutRulesEverythingIsBackedUp() {
    BackupRules rules = BackupRules.all();
    assertTrue(rules.selects("file", "library.json", NONE));
    assertTrue(rules.selects("root", "app_webview/x", NONE));
  }

  @Test
  public void excludesTakeAwayADirectoryOrAFile() {
    // Cadence's <cloud-backup>.
    BackupRules rules = BackupRules.all();
    rules.excludes.add(new BackupRules.Rule("file", "podcasts/audio/", NONE));
    rules.excludes.add(new BackupRules.Rule("file", "google-auth.json", NONE));
    assertTrue(rules.selects("file", "credential_vault.json", NONE));
    assertTrue(rules.selects("file", "podcasts/library.json", NONE));
    assertFalse(rules.selects("file", "podcasts/audio/1.m4a", NONE));
    assertFalse(rules.selects("file", "google-auth.json", NONE));
    assertTrue(rules.selects("database", "cadence.db", NONE));
  }

  @Test
  public void anIncludeLimitsTheBackupToWhatItNames() {
    BackupRules rules = BackupRules.all();
    rules.includes.add(new BackupRules.Rule("sharedpref", "settings", NONE));
    rules.includes.add(new BackupRules.Rule("database", "app.db", NONE));
    assertTrue(rules.selects("sharedpref", "settings.xml", NONE));
    assertFalse(rules.selects("sharedpref", "other.xml", NONE));
    assertTrue(rules.selects("database", "app.db-wal", NONE));
    assertFalse(rules.selects("file", "anything", NONE));
  }

  @Test
  public void theRootDomainNamesTheOthers() {
    BackupRules rules = BackupRules.all();
    rules.excludes.add(new BackupRules.Rule("root", "files/secret", NONE));
    assertFalse(rules.selects("file", "secret/token", NONE));
    assertTrue(rules.selects("file", "public", NONE));
  }

  @Test
  public void requireFlagsKeepsAnIncludeOnlyWithEncryption() {
    BackupRules rules = BackupRules.all();
    rules.includes.add(
        new BackupRules.Rule(
            "file", "tokens", Collections.singletonList(BackupRules.CLIENT_SIDE_ENCRYPTION)));
    assertTrue(rules.selects("file", "tokens/a", ENCRYPTED));
    assertFalse(rules.selects("file", "tokens/a", NONE));
  }
}
