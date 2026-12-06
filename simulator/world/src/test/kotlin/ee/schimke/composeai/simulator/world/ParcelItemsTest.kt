package ee.schimke.composeai.simulator.world

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray

class ParcelItemsTest {

  @Test
  fun everyItemRoundTripsThroughItsJson() {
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

  @Test
  fun theWireFormIsTaggedArrays() {
    val json =
      ParcelItems.toJson(
          ParcelWriter().writeInterfaceToken("a.IFoo").writeInt(3).writeFloat(Float.NaN).items,
        )
        .toString()
    assertEquals("""[["i",0],["s","a.IFoo"],["i",3],["f","NaN"]]""", json)
  }

  @Test
  fun aByteArrayIsItsLengthThenItsBytes() {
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

  @Test
  fun enforceInterfaceSkipsTheHeaderIntsOfAnyWriter() {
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

  @Test
  fun readingTheWrongTypeSaysWhatItFound() {
    val e =
      assertFailsWith<IllegalStateException> { ParcelReader(listOf(ParcelItem.Str("x"))).readInt() }
    assertTrue(e.message!!.contains("Str"))
  }
}
