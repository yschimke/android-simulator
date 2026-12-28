package ee.schimke.composeai.simulator.world

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray

val ParcelItemsTest by testSuite {
  test("every item round trips through its json") {
    val items =
      listOf(
        ParcelItem.I32(-7),
        ParcelItem.I64(Long.MAX_VALUE),
        ParcelItem.F32(0.25f),
        ParcelItem.F32(Float.NaN),
        ParcelItem.F64(Double.NEGATIVE_INFINITY),
        ParcelItem.Str("é ✓"),
        ParcelItem.Str(null),
        ParcelItem.Bytes(byteArrayOf(1, 2, 3)),
        ParcelItem.Binder(BinderRef("com.example", "a1", 3)),
        ParcelItem.Binder(null),
        ParcelItem.Zeros(8),
      )
    val json = ParcelItems.toJson(items).toString()
    val back = ParcelItems.fromJson(Json.parseToJsonElement(json).jsonArray)
    assertEquals(items.filterNot { it is ParcelItem.F32 }, back.filterNot { it is ParcelItem.F32 })
    assertEquals(0.25f, (back[2] as ParcelItem.F32).value)
    assertTrue((back[3] as ParcelItem.F32).value.isNaN())
  }

  test("the wire form is tagged arrays") {
    val json =
      ParcelItems.toJson(
          ParcelWriter().writeInterfaceToken("a.IFoo").writeInt(3).writeFloat(Float.NaN).items,
        )
        .toString()
    assertEquals("""[["i",0],["s","a.IFoo"],["i",3],["f","NaN"]]""", json)
  }

  test("a byte array is its length then its bytes") {
    val items =
      ParcelWriter()
        .writeByteArray(byteArrayOf(9, 8))
        .writeByteArray(null)
        .writeByteArray(ByteArray(0))
        .items
    assertEquals(ParcelItem.I32(2), items[0])
    val reader = ParcelReader(items)
    assertContentEquals(byteArrayOf(9, 8), reader.readByteArray())
    assertNull(reader.readByteArray())
    assertContentEquals(ByteArray(0), reader.readByteArray())
    assertEquals(0, reader.remaining)
  }

  test("enforce interface skips the header ints of any writer") {
    // A device's libbinder writes the strict-mode policy, the work source and a header first.
    val reader =
      ParcelReader(
        listOf(
          ParcelItem.I32(0),
          ParcelItem.I32(-1),
          ParcelItem.I32(0x53595354),
          ParcelItem.Str("a.IFoo"),
          ParcelItem.I32(5),
        ),
      )
    reader.enforceInterface("a.IFoo")
    assertEquals(5, reader.readInt())
  }

  test("reading the wrong type says what it found") {
    val e =
      assertFailsWith<IllegalStateException> { ParcelReader(listOf(ParcelItem.Str("x"))).readInt() }
    assertTrue(e.message!!.contains("Str"))
  }
}
