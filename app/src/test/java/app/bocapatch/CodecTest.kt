package app.bocapatch

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** Vérifie le codec contre deux dumps réels d'un Stradale Profile (UID 4179:0001E2B5). */
class CodecTest {
    // Payload écrit par la machine : 387 / univers 0 / WDMX / Standard
    private val machine = hex(
        "02790442770200000000350779415354524144414c452050524f46494c45000000000000000000000000000000005631" +
        "2e3000000000000056312e302e34000000000f5354524144414c452050524f46494c4500000000000000000000000000" +
        "00000041790001e2b5000000008301000001010101000000000100010100000000000000000102e869f7ff0000000003" +
        "0005000000000000010100010a0000002e000000030000001a0000001100000001000000070000000000000000070001" +
        "e2b5534131353532303933000000000000000000000000000000000000000000000053434c3333303235303830303139" +
        "000000000000000000000000000000000000010000000000000000000000000000000000000000000000000000000000" +
        "000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000" +
        "000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000" +
        "000000000000000000000000000000000000000000000000000000000000000000000056312e302e340000000056312e" +
        "302e342000000056312e302e342000000056312e302e342000000056312e302e342000000056312e302e342000000056" +
        "312e302e342000000056312e302e342000000056312e302e342000000056312e302e342000000056312e302e34200000" +
        "0056312e302e342000000056312e302e3420000000"
    )

    // Payload écrit par l'app officielle après passage à 300 / univers 77
    private val official = hex(
        "02940979a402e914216b350779415354524144414c452050524f46494c45000000000000000000000000000000005631" +
        "2e3000000000000056312e302e3400000000ff5354524144414c452050524f46494c4500000000000000000000000000" +
        "00000041790001e2b5000000002c014d0001010101000000000100010100000000000000000102e869f7ff0000000003" +
        "000500000000000001010001"
    )

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    @Test
    fun parseMachineDump() {
        val t = Codec.parse(machine)
        assertEquals("4179:0001E2B5", t.uid)
        assertEquals(Profiles.STRADALE, t.profile)
        assertEquals(Settings(387, 0, Signal.WDMX, 1), t.settings)
    }

    @Test
    fun parseOfficialAppDump() {
        assertEquals(Settings(300, 77, Signal.WDMX, 1), Codec.parse(official).settings)
    }

    @Test
    fun snapshotIsSelfContainedAndReparsable() {
        val original = Codec.parse(machine)
        val snap = Codec.snapshot(original)
        assertEquals(156, snap.size)
        val again = Codec.parse(snap)
        assertEquals(original.uid, again.uid)
        assertEquals(original.settings, again.settings)
        // Réparation : repartir de la sauvegarde donne le même résultat que repartir du tag d'origine.
        val s = Settings(1, 1, Signal.ARTNET, 1)
        assertArrayEquals(Codec.build(original, s, 42L), Codec.build(again, s, 42L))
    }

    @Test
    fun buildMatchesOfficialAppByteForByte() {
        val out = Codec.build(Codec.parse(machine), Settings(300, 77, Signal.WDMX, 1), 0x6B2114E9L)
        assertArrayEquals(official, out)
    }
}
