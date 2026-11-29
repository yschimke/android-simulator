package ee.schimke.composeai.simulator;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;

/**
 * One transport's backup rules: the {@code <include>} and {@code <exclude>} elements of a {@code
 * fullBackupContent} file, or of a {@code dataExtractionRules} file's {@code <cloud-backup>} or
 * {@code <device-transfer>} section, as Android's {@code FullBackup.BackupScheme} applies them.
 * Nothing of Android's, so it is tested on its own.
 *
 * <ul>
 *   <li>No {@code <include>}: every file of every domain is a candidate. Any {@code <include>}:
 *       only what one names (a file, or a directory and everything under it; {@code "."} or
 *       {@code ""} the whole domain).
 *   <li>{@code <exclude>} then takes away what it names.
 *   <li>An include's {@code requireFlags} keeps it only when the transport has every flag:
 *       {@code clientSideEncryption} (a cloud backup of a device with a screen lock) and {@code
 *       deviceToDeviceTransfer}.
 *   <li>A {@code database} path covers its {@code -journal}, {@code -wal} and {@code -shm}; a
 *       {@code sharedpref} path is the file's name, {@code .xml} added if missing.
 * </ul>
 */
final class BackupRules {

  static final String CLIENT_SIDE_ENCRYPTION = "clientSideEncryption";
  static final String DEVICE_TO_DEVICE = "deviceToDeviceTransfer";

  static final class Rule {
    final String domain;
    final String path;
    final List<String> requireFlags;

    Rule(String domain, String path, List<String> requireFlags) {
      this.domain = domain;
      this.path = normalizePath(path);
      this.requireFlags = requireFlags;
    }
  }

  final List<Rule> includes = new ArrayList<>();
  final List<Rule> excludes = new ArrayList<>();

  /**
   * Whether a section said {@code disableIfNoEncryptionCapabilities="true"}: no cloud backup at
   * all without a screen lock.
   */
  boolean disableIfNoEncryption;

  /** Everything, as with no rules. */
  static BackupRules all() {
    return new BackupRules();
  }

  /** Whether [relativePath] of [domain] is backed up by a transport with [flags]. */
  boolean selects(String domain, String relativePath, List<String> flags) {
    String path = normalizePath(relativePath);
    boolean anyInclude = false;
    boolean included = false;
    for (Rule rule : includes) {
      anyInclude = true;
      if (!flags.containsAll(rule.requireFlags)) continue;
      if (matches(rule, domain, path)) {
        included = true;
        break;
      }
    }
    if (anyInclude && !included) return false;
    for (Rule rule : excludes) {
      if (matches(rule, domain, path)) return false;
    }
    return true;
  }

  private static boolean matches(Rule rule, String domain, String path) {
    if (!rule.domain.equals(domain)) {
      // The root domain holds the others: <include domain="root" path="files"/> names files/.
      if (!"root".equals(rule.domain)) return false;
      String prefix = rootPrefix(domain);
      if (prefix == null) return false;
      path = path.isEmpty() ? prefix : prefix + "/" + path;
    }
    String target = rule.path;
    if ("sharedpref".equals(rule.domain) && !target.isEmpty() && !target.endsWith(".xml")) {
      target = target + ".xml";
    }
    if (target.isEmpty()) return true;
    if (path.equals(target) || path.startsWith(target + "/")) return true;
    if ("database".equals(rule.domain)) {
      for (String suffix : new String[] {"-journal", "-wal", "-shm"}) {
        if (path.equals(target + suffix)) return true;
      }
    }
    return false;
  }

  /** Where a domain lives under the root domain (the data directory). */
  static String rootPrefix(String domain) {
    switch (domain) {
      case "file":
        return "files";
      case "database":
        return "databases";
      case "sharedpref":
        return "shared_prefs";
      case "root":
        return "";
      default:
        return null;
    }
  }

  static String normalizePath(String path) {
    if (path == null) return "";
    String p = path.trim();
    while (p.startsWith("./")) p = p.substring(2);
    if (p.equals(".")) p = "";
    while (p.startsWith("/")) p = p.substring(1);
    while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
    return p;
  }

  /**
   * Reads the rules for [section] ({@code cloud-backup} or {@code device-transfer}) of a {@code
   * <data-extraction-rules>} file, or of a {@code <full-backup-content>} file when [section] is
   * null; null when the file has no such section, so the transport backs up everything.
   */
  static BackupRules parse(XmlPullParser parser, String section)
      throws XmlPullParserException, IOException {
    BackupRules rules = null;
    boolean inSection = section == null;
    int depth = 0;
    for (int event = parser.getEventType();
        event != XmlPullParser.END_DOCUMENT;
        event = parser.next()) {
      if (event == XmlPullParser.START_TAG) {
        depth++;
        String name = parser.getName();
        if (depth == 1) {
          if (section == null) rules = new BackupRules();
          continue;
        }
        if (section != null && depth == 2 && section.equals(name)) {
          inSection = true;
          rules = new BackupRules();
          rules.disableIfNoEncryption =
              "true".equals(attribute(parser, "disableIfNoEncryptionCapabilities"));
          continue;
        }
        if (!inSection || rules == null) continue;
        if ("include".equals(name) || "exclude".equals(name)) {
          String domain = attribute(parser, "domain");
          if (domain == null) continue;
          List<String> flags = new ArrayList<>();
          String required = attribute(parser, "requireFlags");
          if (required != null) {
            for (String flag : required.split("\\|")) {
              if (!flag.trim().isEmpty()) flags.add(flag.trim());
            }
          }
          Rule rule = new Rule(domain, attribute(parser, "path"), flags);
          if ("include".equals(name)) rules.includes.add(rule);
          else rules.excludes.add(rule);
        }
      } else if (event == XmlPullParser.END_TAG) {
        if (section != null && depth == 2 && section.equals(parser.getName())) inSection = false;
        depth--;
      }
    }
    return rules;
  }

  private static String attribute(XmlPullParser parser, String name) {
    for (int i = 0; i < parser.getAttributeCount(); i++) {
      if (name.equals(parser.getAttributeName(i))) return parser.getAttributeValue(i);
    }
    return null;
  }
}
