package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/**
 * {@link AppFunctionMetadata} on the XML androidx.appfunctions' compiler writes (its {@code
 * XmlUtils}: {@code <appfunction>} entries with parameters and a response, shared types in an
 * {@code AppFunctionComponentMetadataDocument}), and the legacy file's ids.
 */
public class AppFunctionMetadataTest {

  private static final String TYPED =
      "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
          + "<appfunctions>\n"
          + "  <appfunction>\n"
          + "    <id>com.example.notes.NoteFunctions#add</id>\n"
          + "    <enabledByDefault>true</enabledByDefault>\n"
          + "    <description>Adds a to b.</description>\n"
          + "    <parameters>\n"
          + "      <dataTypeMetadata><id></id><isNullable>false</isNullable><type>7</type></dataTypeMetadata>\n"
          + "      <id></id><isRequired>true</isRequired><name>a</name>\n"
          + "      <description>The first.</description>\n"
          + "    </parameters>\n"
          + "    <parameters>\n"
          + "      <dataTypeMetadata><id></id><isNullable>false</isNullable><type>7</type></dataTypeMetadata>\n"
          + "      <id></id><isRequired>true</isRequired><name>b</name>\n"
          + "    </parameters>\n"
          + "    <response><id></id><valueType><id></id><isNullable>false</isNullable><type>7</type></valueType></response>\n"
          + "    <functionId>com.example.notes.NoteFunctions#add</functionId>\n"
          + "  </appfunction>\n"
          + "  <appfunction>\n"
          + "    <id>com.example.notes.NoteFunctions#createNote</id>\n"
          + "    <enabledByDefault>false</enabledByDefault>\n"
          + "    <description>Creates a note.</description>\n"
          + "    <parameters>\n"
          + "      <dataTypeMetadata><dataTypeReference>com.example.notes.CreateNoteParams</dataTypeReference>"
          + "<id></id><isNullable>false</isNullable><type>11</type></dataTypeMetadata>\n"
          + "      <id></id><isRequired>true</isRequired><name>params</name>\n"
          + "    </parameters>\n"
          + "    <parameters>\n"
          + "      <dataTypeMetadata><id></id><isNullable>false</isNullable>"
          + "<itemType><id></id><isNullable>false</isNullable><type>8</type></itemType><type>10</type></dataTypeMetadata>\n"
          + "      <id></id><isRequired>false</isRequired><name>tags</name>\n"
          + "    </parameters>\n"
          + "    <parameters>\n"
          + "      <dataTypeMetadata><id></id><isNullable>true</isNullable><type>5</type></dataTypeMetadata>\n"
          + "      <id></id><isRequired>false</isRequired><name>weight</name>\n"
          + "    </parameters>\n"
          + "    <response><id></id><valueType><dataTypeReference>com.example.notes.Note</dataTypeReference>"
          + "<id></id><isNullable>false</isNullable><type>11</type></valueType>"
          + "<description>The note made.</description></response>\n"
          + "    <deprecation><id></id><message>Use createNoteV2</message></deprecation>\n"
          + "    <functionId>com.example.notes.NoteFunctions#createNote</functionId>\n"
          + "  </appfunction>\n"
          + "  <appfunction>\n"
          + "    <id>com.example.notes.NoteFunctions#share</id>\n"
          + "    <parameters>\n"
          + "      <dataTypeMetadata><dataTypeReference>com.example.notes.Target</dataTypeReference>"
          + "<id></id><isNullable>false</isNullable><type>11</type></dataTypeMetadata>\n"
          + "      <id></id><isRequired>true</isRequired><name>target</name>\n"
          + "    </parameters>\n"
          + "    <response><id></id><valueType><id></id><isNullable>false</isNullable><type>0</type></valueType></response>\n"
          + "    <functionId>com.example.notes.NoteFunctions#share</functionId>\n"
          + "  </appfunction>\n"
          + "  <AppFunctionComponentMetadataDocument>\n"
          + "    <dataTypes>\n"
          + "      <dataTypeMetadata><id></id><isNullable>true</isNullable>"
          + "<objectQualifiedName>com.example.notes.CreateNoteParams</objectQualifiedName>"
          + "<properties><dataTypeMetadata><id></id><isNullable>false</isNullable><type>8</type></dataTypeMetadata><id></id><name>title</name></properties>"
          + "<properties><dataTypeMetadata><id></id><isNullable>false</isNullable><type>8</type>"
          + "<enumValues>LOW</enumValues><enumValues>HIGH</enumValues></dataTypeMetadata><id></id><name>priority</name></properties>"
          + "<required>title</required><type>3</type></dataTypeMetadata>\n"
          + "      <id></id><name>com.example.notes.CreateNoteParams</name>\n"
          + "    </dataTypes>\n"
          + "    <dataTypes>\n"
          + "      <dataTypeMetadata><id></id><isNullable>false</isNullable>"
          + "<objectQualifiedName>com.example.notes.Note</objectQualifiedName>"
          + "<properties><dataTypeMetadata><id></id><isNullable>false</isNullable><type>6</type></dataTypeMetadata><id></id><name>id</name></properties>"
          + "<properties><dataTypeMetadata><id></id><isNullable>false</isNullable><type>8</type></dataTypeMetadata><id></id><name>title</name></properties>"
          + "<properties><dataTypeMetadata><id></id><isNullable>false</isNullable>"
          + "<itemType><id></id><isNullable>false</isNullable><type>8</type></itemType><type>10</type></dataTypeMetadata><id></id><name>tags</name></properties>"
          + "<properties><dataTypeMetadata><dataTypeReference>com.example.notes.Note</dataTypeReference><id></id><isNullable>true</isNullable><type>11</type></dataTypeMetadata><id></id><name>parent</name></properties>"
          + "<required>id</required><type>3</type></dataTypeMetadata>\n"
          + "      <id></id><name>com.example.notes.Note</name>\n"
          + "    </dataTypes>\n"
          + "    <dataTypes>\n"
          + "      <dataTypeMetadata><id></id><isNullable>false</isNullable>"
          + "<oneOf><id></id><isNullable>false</isNullable><objectQualifiedName>com.example.notes.Target.Email</objectQualifiedName>"
          + "<properties><dataTypeMetadata><id></id><isNullable>false</isNullable><type>8</type></dataTypeMetadata><id></id><name>address</name></properties>"
          + "<required>address</required><type>3</type></oneOf>"
          + "<oneOf><id></id><isNullable>false</isNullable><objectQualifiedName>com.example.notes.Target.Chat</objectQualifiedName>"
          + "<properties><dataTypeMetadata><id></id><isNullable>false</isNullable><type>6</type></dataTypeMetadata><id></id><name>room</name></properties>"
          + "<type>3</type></oneOf>"
          + "<type>14</type></dataTypeMetadata>\n"
          + "      <id></id><name>com.example.notes.Target</name>\n"
          + "    </dataTypes>\n"
          + "    <id>com.example.notes.NotesService</id>\n"
          + "  </AppFunctionComponentMetadataDocument>\n"
          + "</appfunctions>\n";

  private static final String LEGACY =
      "<appfunctions>\n"
          + "  <appfunction><function_id>com.example.notes.NoteFunctions#add</function_id>"
          + "<enabled_by_default>true</enabled_by_default></appfunction>\n"
          + "  <appfunction><function_id>com.example.notes.Platform#ping</function_id>"
          + "<schema_category>debug</schema_category><schema_name>ping</schema_name>"
          + "<schema_version>1</schema_version></appfunction>\n"
          + "</appfunctions>\n";

  private static AppFunctionMetadata read() {
    AppFunctionMetadata m = new AppFunctionMetadata();
    m.read("notes_service.xml", stream(TYPED));
    m.read("notes_service-v1.xml", stream(LEGACY));
    m.read("strings.xml", stream("<resources><string name=\"x\">y</string></resources>"));
    return m;
  }

  private static ByteArrayInputStream stream(String s) {
    return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8));
  }

  /** The document an agent's search gets back: typed as the schema androidx publishes says. */
  @Test
  public void aFunctionIsIndexedAsItsTypedDocument() {
    AppFunctionMetadata metadata = new AppFunctionMetadata();
    metadata.read(
        "notes.xml", new ByteArrayInputStream(TYPED.getBytes(StandardCharsets.UTF_8)));

    AppFunctionMetadata.Doc add =
        metadata.function("com.example.notes.NoteFunctions#add").document;
    assertEquals("AppFunctionStaticMetadata", add.schemaType);
    assertEquals(java.util.List.of(true), add.properties.get("enabledByDefault").values);
    AppFunctionMetadata.Prop parameters = add.properties.get("parameters");
    assertEquals(2, parameters.values.size());
    AppFunctionMetadata.Doc a = (AppFunctionMetadata.Doc) parameters.values.get(0);
    assertEquals("AppFunctionParameterMetadataDocument", a.schemaType);
    AppFunctionMetadata.Doc type =
        (AppFunctionMetadata.Doc) a.properties.get("dataTypeMetadata").values.get(0);
    assertEquals(AppFunctionMetadata.Kind.LONG, type.properties.get("type").kind);
    assertEquals(java.util.List.of(7L), type.properties.get("type").values);

    assertEquals(1, metadata.componentDocuments().size());
    AppFunctionMetadata.Doc components = metadata.componentDocuments().get(0);
    assertEquals("AppFunctionComponentMetadataDocument", components.schemaType);
    assertEquals(
        AppFunctionMetadata.Kind.DOCUMENT, components.properties.get("dataTypes").kind);
  }

  @Test
  public void readsEachFunctionOnceKeepingItsTypedDeclaration() {
    AppFunctionMetadata m = read();
    assertEquals(4, m.functions().size());
    AppFunctionMetadata.Function add = m.function("com.example.notes.NoteFunctions#add");
    assertTrue(add.typed);
    assertEquals("notes_service.xml", add.asset);
    assertEquals("Adds a to b.", add.description);
    AppFunctionMetadata.Function ping = m.function("com.example.notes.Platform#ping");
    assertFalse(ping.typed);
    assertEquals("ping", ping.schemaName);
    assertEquals("1", ping.schemaVersion);
    AppFunctionMetadata.Function create = m.function("com.example.notes.NoteFunctions#createNote");
    assertEquals(Boolean.FALSE, create.enabledByDefault);
    assertEquals("Use createNoteV2", create.deprecation);
    assertTrue(m.problems().isEmpty());
  }

  @Test
  public void inputSchemaSpellsOutParametersAndReferences() throws Exception {
    AppFunctionMetadata m = read();
    JSONObject add = AppFunctionMetadata.inputSchema(m.function("com.example.notes.NoteFunctions#add"));
    JSONObject a = add.getJSONObject("properties").getJSONObject("a");
    assertEquals("integer", a.getString("type"));
    assertEquals(Integer.MAX_VALUE, a.getLong("maximum"));
    assertEquals("The first.", a.getString("description"));
    assertEquals(2, add.getJSONArray("required").length());
    assertFalse(add.getBoolean("additionalProperties"));

    JSONObject create =
        AppFunctionMetadata.inputSchema(m.function("com.example.notes.NoteFunctions#createNote"));
    JSONObject props = create.getJSONObject("properties");
    JSONObject params = props.getJSONObject("params");
    // The shared type is nullable as the compiler writes it; this use of it is not.
    assertEquals("object", params.getString("type"));
    assertEquals("title", params.getJSONArray("required").getString(0));
    JSONArray priorities = params.getJSONObject("properties").getJSONObject("priority").getJSONArray("enum");
    assertEquals("HIGH", priorities.getString(1));
    assertEquals("array", props.getJSONObject("tags").getString("type"));
    JSONArray weight = props.getJSONObject("weight").getJSONArray("type");
    assertEquals("number", weight.getString(0));
    assertEquals("null", weight.getString(1));
    assertEquals(1, create.getJSONArray("required").length());

    JSONObject out =
        AppFunctionMetadata.outputSchema(m.function("com.example.notes.NoteFunctions#createNote"));
    JSONObject note = out.getJSONObject("properties").getJSONObject("result");
    assertEquals("The note made.", note.getString("description"));
    // The recursive `parent` is left as a (nullable) object rather than spelled out again.
    JSONObject parent = note.getJSONObject("properties").getJSONObject("parent");
    assertTrue(parent.getString("description").contains("recursive"));
    assertEquals("null", parent.getJSONArray("type").getString(1));

    JSONObject share =
        AppFunctionMetadata.outputSchema(m.function("com.example.notes.NoteFunctions#share"));
    assertEquals(0, share.getJSONObject("properties").length());
    JSONObject target =
        AppFunctionMetadata.inputSchema(m.function("com.example.notes.NoteFunctions#share"))
            .getJSONObject("properties")
            .getJSONObject("target");
    JSONObject email = target.getJSONArray("oneOf").getJSONObject(0);
    assertEquals(
        "com.example.notes.Target.Email",
        email.getJSONObject("properties").getJSONObject("@type").getString("const"));

    JSONObject untyped =
        AppFunctionMetadata.inputSchema(m.function("com.example.notes.Platform#ping"));
    assertTrue(untyped.getBoolean("additionalProperties"));
  }

  @Test
  public void encodesParametersAsTheDeclaredTypes() throws Exception {
    AppFunctionMetadata m = read();
    AppFunctionMetadata.Function create = m.function("com.example.notes.NoteFunctions#createNote");
    AppFunctionMetadata.Doc doc =
        AppFunctionMetadata.encode(
            new JSONObject(
                "{\"params\":{\"title\":\"Milk\",\"priority\":\"HIGH\"},\"tags\":[],\"weight\":2,"
                    + "\"extra\":true}"),
            create);
    AppFunctionMetadata.Prop params = doc.properties.get("params");
    assertEquals(AppFunctionMetadata.Kind.DOCUMENT, params.kind);
    AppFunctionMetadata.Doc nested = (AppFunctionMetadata.Doc) params.values.get(0);
    assertEquals("com.example.notes.CreateNoteParams", nested.schemaType);
    assertEquals("Milk", nested.properties.get("title").values.get(0));
    // An empty list is still a list; a Float given as 2 is a double; undeclared goes as JSON says.
    assertEquals(AppFunctionMetadata.Kind.STRING, doc.properties.get("tags").kind);
    assertTrue(doc.properties.get("tags").values.isEmpty());
    assertEquals(AppFunctionMetadata.Kind.DOUBLE, doc.properties.get("weight").kind);
    assertEquals(2.0, doc.properties.get("weight").values.get(0));
    assertEquals(AppFunctionMetadata.Kind.BOOLEAN, doc.properties.get("extra").kind);

    AppFunctionMetadata.Function add = m.function("com.example.notes.NoteFunctions#add");
    AppFunctionMetadata.Doc sum = AppFunctionMetadata.encode(new JSONObject("{\"a\":20,\"b\":22.0}"), add);
    assertEquals(AppFunctionMetadata.Kind.LONG, sum.properties.get("b").kind);
    assertEquals(22L, sum.properties.get("b").values.get(0));
    IllegalArgumentException wrong =
        assertThrows(
            IllegalArgumentException.class,
            () -> AppFunctionMetadata.encode(new JSONObject("{\"a\":\"twenty\"}"), add));
    assertTrue(wrong.getMessage(), wrong.getMessage().startsWith("params.a: expected an Int"));
    assertThrows(
        IllegalArgumentException.class,
        () -> AppFunctionMetadata.encode(new JSONObject("{\"a\":3000000000}"), add));
  }

  @Test
  public void aOneOfObjectIsTheVariantItsTypeNames() throws Exception {
    AppFunctionMetadata m = read();
    AppFunctionMetadata.Function share = m.function("com.example.notes.NoteFunctions#share");
    AppFunctionMetadata.Doc doc =
        AppFunctionMetadata.encode(
            new JSONObject("{\"target\":{\"@type\":\"Chat\",\"room\":7}}"), share);
    AppFunctionMetadata.Doc target = (AppFunctionMetadata.Doc) doc.properties.get("target").values.get(0);
    assertEquals("com.example.notes.Target.Chat", target.schemaType);
    assertEquals(AppFunctionMetadata.Kind.LONG, target.properties.get("room").kind);
    assertNull(target.properties.get("@type"));
    IllegalArgumentException unnamed =
        assertThrows(
            IllegalArgumentException.class,
            () -> AppFunctionMetadata.encode(new JSONObject("{\"target\":{\"room\":7}}"), share));
    assertTrue(unnamed.getMessage().contains("@type"));
  }

  @Test
  public void decodesTheReturnValueAsDeclared() throws Exception {
    AppFunctionMetadata m = read();
    AppFunctionMetadata.Function create = m.function("com.example.notes.NoteFunctions#createNote");
    AppFunctionMetadata.Doc note = new AppFunctionMetadata.Doc();
    note.schemaType = "com.example.notes.Note";
    AppFunctionMetadata.Prop id = new AppFunctionMetadata.Prop(AppFunctionMetadata.Kind.LONG);
    id.values.add(5L);
    note.properties.put("id", id);
    AppFunctionMetadata.Prop tags = new AppFunctionMetadata.Prop(AppFunctionMetadata.Kind.STRING);
    tags.values.add("one");
    note.properties.put("tags", tags);
    AppFunctionMetadata.Doc result = new AppFunctionMetadata.Doc();
    AppFunctionMetadata.Prop value = new AppFunctionMetadata.Prop(AppFunctionMetadata.Kind.DOCUMENT);
    value.values.add(note);
    result.properties.put(AppFunctionMetadata.RETURN_VALUE, value);

    JSONObject json = AppFunctionMetadata.decode(result, create);
    JSONObject decoded = json.getJSONObject(AppFunctionMetadata.RETURN_VALUE);
    assertEquals(5, decoded.getLong("id"));
    // A list of one stays a list, as declared.
    assertEquals("one", decoded.getJSONArray("tags").getString(0));
    // Untyped, a single value is itself.
    assertEquals(
        "one",
        AppFunctionMetadata.decodeInferred(note).getString("tags"));
  }

  @Test
  public void aNullableReferenceToANullableOneOfHasOneNullBranch() throws Exception {
    AppFunctionMetadata.Type variant = AppFunctionMetadata.Type.of(AppFunctionMetadata.OBJECT);
    variant.qualifiedName = "x.A";
    AppFunctionMetadata.Type shared = AppFunctionMetadata.Type.of(AppFunctionMetadata.ONE_OF);
    shared.nullable = true;
    shared.oneOf.add(variant);
    AppFunctionMetadata.Type ref = AppFunctionMetadata.Type.of(AppFunctionMetadata.REFERENCE);
    ref.reference = "x.Shared";
    ref.nullable = true;
    AppFunctionMetadata.Function f = new AppFunctionMetadata.Function();
    f.id = "x#y";
    f.typed = true;
    f.components = java.util.Collections.singletonMap("x.Shared", shared);
    f.parameters.add(new AppFunctionMetadata.Parameter("p", false, "", ref));
    JSONArray branches =
        AppFunctionMetadata.inputSchema(f)
            .getJSONObject("properties")
            .getJSONObject("p")
            .getJSONArray("oneOf");
    int nulls = 0;
    for (int i = 0; i < branches.length(); i++) {
      if ("null".equals(branches.getJSONObject(i).opt("type"))) nulls++;
    }
    assertEquals(1, nulls);
  }

  @Test
  public void bytesAreBase64() throws Exception {
    AppFunctionMetadata.Function f = new AppFunctionMetadata.Function();
    f.id = "x#y";
    f.typed = true;
    AppFunctionMetadata.Type bytes = AppFunctionMetadata.Type.of(AppFunctionMetadata.BYTES);
    f.parameters.add(new AppFunctionMetadata.Parameter("data", true, "", bytes));
    AppFunctionMetadata.Doc doc = AppFunctionMetadata.encode(new JSONObject("{\"data\":\"AQID\"}"), f);
    assertArrayEquals(new byte[] {1, 2, 3}, (byte[]) doc.properties.get("data").values.get(0));
  }
}
