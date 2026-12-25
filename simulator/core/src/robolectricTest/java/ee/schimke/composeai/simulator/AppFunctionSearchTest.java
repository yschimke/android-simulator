package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.appsearch.GenericDocument;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.annotation.Config;

/**
 * {@link AppFunctions.Api37}: what an agent's search for an app's functions finds, in the
 * platform's types, which androidx.appfunctions reads the parameters and shared types back from.
 */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 37)
public class AppFunctionSearchTest {
  private static final String PKG = "com.example.notes";
  private static final String TYPES = "android.app.appfunctions.";

  private static final String XML =
      "<appfunctions>"
          + "<appfunction><id>Notes#create</id><enabledByDefault>true</enabledByDefault>"
          + "<description>Creates a note.</description>"
          + "<schemaCategory>notes</schemaCategory><schemaName>createNote</schemaName>"
          + "<schemaVersion>2</schemaVersion>"
          + "<parameters><name>title</name><isRequired>true</isRequired>"
          + "<dataTypeMetadata><isNullable>false</isNullable><type>8</type></dataTypeMetadata></parameters>"
          + "<parameters><name>tag</name><isRequired>false</isRequired>"
          + "<dataTypeMetadata><isNullable>true</isNullable><type>8</type></dataTypeMetadata></parameters>"
          + "<functionId>Notes#create</functionId></appfunction>"
          + "<appfunction><id>Notes#wipe</id><enabledByDefault>false</enabledByDefault>"
          + "<functionId>Notes#wipe</functionId></appfunction>"
          + "<AppFunctionComponentMetadataDocument><dataTypes><name>com.example.Note</name>"
          + "<dataTypeMetadata><type>3</type><required>title</required></dataTypeMetadata>"
          + "</dataTypes></AppFunctionComponentMetadataDocument>"
          + "</appfunctions>";

  private static AppFunctionMetadata metadata() {
    AppFunctionMetadata metadata = new AppFunctionMetadata();
    metadata.read("notes.xml", new ByteArrayInputStream(XML.getBytes(StandardCharsets.UTF_8)));
    return metadata;
  }

  private static Object get(Object target, String getter) throws Exception {
    return target.getClass().getMethod(getter).invoke(target);
  }

  /** A search spec, with [setter] called with [value] when there is one. */
  private static Object spec(String setter, Class<?> type, Object value) throws Exception {
    Class<?> builder = Class.forName(TYPES + "AppFunctionSearchSpec$Builder");
    Object b = builder.getConstructor().newInstance();
    if (setter != null) builder.getMethod(setter, type).invoke(b, value);
    return builder.getMethod("build").invoke(b);
  }

  private static List<String> ids(List<Object> found) throws Exception {
    List<String> ids = new ArrayList<>();
    for (Object f : found) ids.add((String) get(get(f, "getName"), "getFunctionIdentifier"));
    return ids;
  }

  @Test
  public void aSearchReturnsTheFunctionsWithTheirTypedDocuments() throws Exception {
    List<Object> found = AppFunctions.Api37.search(metadata(), PKG, spec(null, null, null));

    assertEquals(List.of("Notes#create", "Notes#wipe"), ids(found));
    Object create = found.get(0);
    assertEquals("createNote", get(get(create, "getSchemaMetadata"), "getName"));
    assertNull(get(found.get(1), "getSchemaMetadata"));
    GenericDocument document = (GenericDocument) get(create, "getMetadataDocument");
    assertEquals("Creates a note.", document.getPropertyString("description"));
    assertTrue(document.getPropertyBoolean("enabledByDefault"));
    GenericDocument[] parameters = document.getPropertyDocumentArray("parameters");
    assertEquals(2, parameters.length);
    assertEquals("AppFunctionParameterMetadataDocument", parameters[0].getSchemaType());
    assertEquals(8, parameters[0].getPropertyDocument("dataTypeMetadata").getPropertyLong("type"));
  }

  @Test
  public void theSharedTypesComeWithThePackage() throws Exception {
    Object found = AppFunctions.Api37.search(metadata(), PKG, spec(null, null, null)).get(0);

    Object pkg = get(found, "getPackageMetadata");
    assertEquals(PKG, get(pkg, "getPackageName"));
    GenericDocument components =
        ((GenericDocument) get(pkg, "getMetadataDocument"))
            .getPropertyDocumentArray("topLevelMetadataDocuments")[0];
    assertEquals("AppFunctionComponentMetadataDocument", components.getSchemaType());
    assertEquals(
        "com.example.Note", components.getPropertyDocument("dataTypes").getPropertyString("name"));
  }

  @Test
  public void aSearchIsNarrowedByItsSpec() throws Exception {
    AppFunctionMetadata metadata = metadata();

    assertEquals(
        List.of("Notes#create"),
        ids(
            AppFunctions.Api37.search(
                metadata, PKG, spec("setSchemaCategory", String.class, "notes"))));
    assertTrue(
        AppFunctions.Api37.search(
                metadata,
                PKG,
                spec("setPackageNames", java.util.Set.class, java.util.Set.of("com.other")))
            .isEmpty());
  }

  @Test
  public void aStateIsAsDeclaredAndAnUnknownFunctionHasNone() throws Exception {
    Class<?> name = Class.forName(TYPES + "AppFunctionName");
    var create = name.getConstructor(String.class, String.class);

    List<Object> states =
        AppFunctions.Api37.states(
            metadata(),
            PKG,
            List.of(
                create.newInstance(PKG, "Notes#create"),
                create.newInstance(PKG, "Notes#wipe"),
                create.newInstance(PKG, "Notes#gone"),
                create.newInstance("com.other", "Notes#create")));

    assertEquals(2, states.size());
    assertTrue((Boolean) get(states.get(0), "isEnabled"));
    assertFalse((Boolean) get(states.get(1), "isEnabled"));
  }
}
