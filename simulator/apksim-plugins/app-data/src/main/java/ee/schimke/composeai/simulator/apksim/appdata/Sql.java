package ee.schimke.composeai.simulator.apksim.appdata;

import java.util.Locale;

/** What a statement is, by its words. */
final class Sql {
  private Sql() {}

  /** Without comments, and without the empty statements that SQLite skips at the start. */
  static String bare(String sql) {
    return sql.replaceAll("(?s)--[^\\n]*|/\\*.*?(\\*/|$)", " ").replaceFirst("^[\\s;]+", "").trim();
  }

  static String first(String sql) {
    return bare(sql).replaceFirst("(?s)\\W.*", "").toUpperCase(Locale.ROOT);
  }

  /** Whether a statement changes nothing for certain. A WITH may end in an UPDATE, and a PRAGMA may set what it names. */
  static boolean reads(String sql) {
    String s = bare(sql).toUpperCase(Locale.ROOT);
    return switch (first(sql)) {
      case "SELECT", "VALUES" -> true;
      // Not a PRAGMA's: SQLite sets a flag while it compiles the statement.
      case "EXPLAIN" -> s.matches("(?s)EXPLAIN\\s+(QUERY\\s+PLAN\\s+)?(SELECT|VALUES|WITH|INSERT|REPLACE|UPDATE|DELETE)\\b.*");
      // The whole text: what looks like a comment may be in a literal, and hide the rest.
      case "WITH" -> !sql.toUpperCase(Locale.ROOT).matches("(?s).*\\b(INSERT|UPDATE|DELETE|REPLACE)\\b.*");
      case "PRAGMA" -> s.matches("(?s)PRAGMA\\s+(\\w+\\.)?("
          + "(TABLE_INFO|TABLE_XINFO|INDEX_INFO|INDEX_XINFO|INDEX_LIST|FOREIGN_KEY_LIST|FOREIGN_KEY_CHECK|INTEGRITY_CHECK|QUICK_CHECK)\\s*(\\([^()]*\\))?"
          + "|TABLE_LIST|DATABASE_LIST|USER_VERSION|SCHEMA_VERSION|JOURNAL_MODE|FOREIGN_KEYS|PAGE_COUNT|PAGE_SIZE|ENCODING|COMPILE_OPTIONS)\\s*;?");
      default -> false;
    };
  }
}
