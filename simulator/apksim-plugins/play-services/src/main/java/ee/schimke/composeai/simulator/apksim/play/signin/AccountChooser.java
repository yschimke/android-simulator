package ee.schimke.composeai.simulator.apksim.play.signin;

import android.app.Activity;
import android.app.Application;
import ee.schimke.composeai.simulator.apksim.play.gms.PlayServices;
import ee.schimke.composeai.simulator.apksim.play.gms.Sheet;
import ee.schimke.composeai.simulator.apksim.play.signin.GoogleAccounts.Account;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Play services' account sheet. A test run has nobody to choose (on a device the sheet is another app's window), so
 * there the first account is taken at once. {@code google choose} says otherwise for both.
 */
final class AccountChooser {
  private static final String USAGE = "usage: google | google accounts EMAIL...|none | google choose ask|first|cancel|EMAIL|PASSKEY_USER"
      + " | google passkeys [add RP_ID USER [USER_ID]|clear] | google restore-key [export|import KEY|clear]";
  private static final String ASK = "ask";
  private static final String FIRST = "first";
  private static final String CANCEL = "cancel";

  private static volatile String choice;

  private AccountChooser() {}

  static void reset() {
    choice = null;
  }

  private static String choice() {
    String set = choice;
    return set != null ? set : PlayServices.context().testRun() ? FIRST : ASK;
  }

  /** The {@code google} command. */
  static String command(Application app, String[] a) {
    if (a.length == 1) {
      Account in = GoogleAccounts.current(app);
      return "accounts=" + GoogleAccounts.onDevice().stream().map(Account::email).toList() + " choose=" + choice()
          + " signed-in=" + (in == null ? "none" : in.email());
    }
    if (a[1].equals("passkeys") || a[1].equals("restore-key")) {
      List<String> rest = List.of(a).subList(2, a.length);
      String said = a[1].equals("passkeys") ? Passkeys.command(app, rest) : RestoreKeys.command(app, rest);
      return said == null ? USAGE : said;
    }
    if (a.length < 3) return USAGE;
    List<String> given = List.of(a).subList(2, a.length);
    boolean emails = given.stream().allMatch(e -> e.matches("[^@,\\s]+@[^@,\\s]+"));
    switch (a[1]) {
      case "accounts" -> {
        if (!emails && !given.equals(List.of("none"))) return USAGE;
        GoogleAccounts.change(String.join(" ", given));
      }
      case "choose" -> {
        boolean passkey = Passkeys.all(app).stream().anyMatch(k -> k.user().equalsIgnoreCase(a[2]));
        if (given.size() > 1 || !emails && !passkey && !Set.of(ASK, FIRST, CANCEL).contains(a[2])) return USAGE;
        choice = a[2];
      }
      default -> {
        return USAGE;
      }
    }
    return "ok";
  }

  /** Whether the user, or the choice set for them, agrees to save a passkey of {@code user}. */
  static void create(Activity over, Application app, String user, Consumer<Boolean> answer) {
    String choice = choice();
    if (!choice.equals(ASK)) {
      answer.accept(!choice.equals(CANCEL));
      return;
    }
    CharSequence label = app.getApplicationInfo().loadLabel(app.getPackageManager());
    Sheet.<Boolean>show(over, (sheet, done) -> sheet.setTitle("Create a passkey for " + label + "?").setMessage(user)
        .setPositiveButton("Create", (d, w) -> done.accept(true))
        .setNegativeButton(android.R.string.cancel, (d, w) -> done.accept(false)), yes -> answer.accept(yes != null && yes));
  }

  /** Answers with the account chosen, or null when the sheet is closed without one. */
  static void choose(Activity over, Application app, List<Account> from, Consumer<Account> answer) {
    if (from.isEmpty()) {
      System.err.println("[apksim] Google sign-in: no account on the device, cancelled");
      answer.accept(null);
      return;
    }
    String choice = choice();
    if (!choice.equals(ASK)) {
      Account chosen = choice.equals(FIRST) ? from.get(0)
          : choice.equals(CANCEL) ? null  // before the names: a saved password's may be "cancel"
          : from.stream().filter(a -> a.email().equalsIgnoreCase(choice)).findFirst().orElse(null);
      if (chosen == null) System.err.println("[apksim] Google sign-in: cancelled, as `google choose " + choice + "` says");
      answer.accept(chosen);
      return;
    }
    CharSequence[] names = from.stream()
        .map(a -> a.google() ? a.name() + "\n" + a.email() : a.email() + (a.passkey() != null ? "\nPasskey" : "\nSaved password")).toArray(CharSequence[]::new);
    CharSequence label = app.getApplicationInfo().loadLabel(app.getPackageManager());
    Sheet.<Account>show(over, (sheet, done) -> sheet.setTitle("Choose an account for " + label)
        .setItems(names, (d, at) -> done.accept(from.get(at)))
        .setNegativeButton(android.R.string.cancel, (d, w) -> done.accept(null)), answer);
  }
}
