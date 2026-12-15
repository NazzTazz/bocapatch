package app.bocapatch

/**
 * Format du payload NFC Ayrton (nfcVersion 02), enregistrement NDEF MIME
 * "application/octet-stream". Pur Kotlin, sans dépendance Android : testable sur PC.
 *
 *   0      nfcVersion (02)
 *   1..4   CRC-32/MPEG-2 de payload[5..fin], little-endian
 *   5      dataType
 *   6..9   horodatage Unix, little-endian
 *   14..45 folderName (identifie le modèle)
 *   66     writer (FF = écrit par une app, 0F = écrit par la machine)
 *   99..104 UID RDM
 *   109    adresse DMX (u16 LE), 111 univers (u16 LE), 113 signal
 *   puis mode et options, selon le modèle. Au-delà de writeLen : lecture seule.
 */

class CodecException(message: String) : Exception(message)

enum class Signal(val code: Int, val label: String) {
    DMX(0, "DMX"), WDMX(1, "WDMX"), ARTNET(2, "Art-Net"), SACN(3, "sACN");

    companion object {
        fun of(code: Int): Signal =
            entries.firstOrNull { it.code == code } ?: throw CodecException("Signal inconnu : $code")
    }
}

/** Ce qui change d'un modèle à l'autre. Valeurs issues des définitions JSON Ayrton. */
data class Profile(
    val folder: String,
    val writeLen: Int,      // longueur de la zone inscriptible (= ce que l'app officielle écrit)
    val modeOffset: Int,
    val modes: List<String>,
)

object Profiles {
    val STRADALE = Profile("STRADALE PROFILE", 156, 114, listOf("Extended (65)", "Standard (42)"))
    val NANDO_502 = Profile("NANDO 502 WASH", 158, 126, listOf("Standard", "Basic", "Extend Ring", "Extend Pixel"))
    val all = listOf(STRADALE, NANDO_502)

    fun find(folder: String): Profile? = all.firstOrNull { it.folder.equals(folder.trim(), ignoreCase = true) }

    /** Convention maison : 1xx = spots Stradale, 2xx = washes Nando. Sert aux libellés des tables. */
    fun forId(id: Int): Profile? = when (id) {
        in 100..199 -> STRADALE
        in 200..299 -> NANDO_502
        else -> null
    }
}

data class Settings(val address: Int, val universe: Int, val signal: Signal, val mode: Int)

class TagData(val payload: ByteArray, val profile: Profile) {
    /** UID RDM, ex. "4179:0001E2B5". */
    val uid: String
        get() {
            val h = (Codec.OFF_UID until Codec.OFF_UID + 6).joinToString("") { "%02X".format(payload[it]) }
            return h.substring(0, 4) + ":" + h.substring(4)
        }
    val settings: Settings
        get() = Settings(
            address = Codec.u16(payload, Codec.OFF_ADDR),
            universe = Codec.u16(payload, Codec.OFF_UNIV),
            signal = Signal.of(payload[Codec.OFF_SIGNAL].toInt() and 0xFF),
            mode = payload[profile.modeOffset].toInt() and 0xFF,
        )
}

object Codec {
    const val OFF_CRC = 1
    const val OFF_TIME = 6
    const val OFF_FOLDER = 14
    const val LEN_FOLDER = 32
    const val OFF_WRITER = 66
    const val OFF_UID = 99
    const val OFF_ADDR = 109
    const val OFF_UNIV = 111
    const val OFF_SIGNAL = 113

    fun crc32Mpeg2(data: ByteArray, from: Int, to: Int): Long {
        var c = 0xFFFFFFFFL
        for (i in from until to) {
            c = c xor ((data[i].toLong() and 0xFF) shl 24)
            repeat(8) {
                c = if (c and 0x80000000L != 0L) ((c shl 1) xor 0x04C11DB7L) and 0xFFFFFFFFL
                else (c shl 1) and 0xFFFFFFFFL
            }
        }
        return c
    }

    fun u16(b: ByteArray, off: Int): Int = (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun putU16(b: ByteArray, off: Int, v: Int) {
        b[off] = v.toByte(); b[off + 1] = (v shr 8).toByte()
    }

    private fun u32(b: ByteArray, off: Int): Long =
        (0..3).fold(0L) { acc, i -> acc or ((b[off + i].toLong() and 0xFF) shl (8 * i)) }

    private fun putU32(b: ByteArray, off: Int, v: Long) {
        for (i in 0..3) b[off + i] = (v shr (8 * i)).toByte()
    }

    /** Valide et identifie un payload lu sur une machine. Refuse tout ce qui n'est pas reconnu. */
    fun parse(payload: ByteArray): TagData {
        if (payload.size < OFF_SIGNAL + 1) throw CodecException("Payload trop court (${payload.size} octets)")
        if (payload[0].toInt() != 2) throw CodecException("Version NFC non gérée : ${payload[0]}")
        val folder = String(payload, OFF_FOLDER, LEN_FOLDER, Charsets.US_ASCII).trim('\u0000', ' ')
        val profile = Profiles.find(folder) ?: throw CodecException("Modèle non géré : $folder")
        if (payload.size < profile.writeLen) throw CodecException("Payload incomplet pour ${profile.folder}")
        if (crc32Mpeg2(payload, 5, payload.size) != u32(payload, OFF_CRC)) throw CodecException("CRC invalide")
        return TagData(payload, profile)
    }

    /**
     * Copie autonome de la zone inscriptible, CRC recalculé : sert de sauvegarde pour
     * réparer un tag retrouvé vide. Relisible par [parse].
     */
    fun snapshot(tag: TagData): ByteArray {
        val out = tag.payload.copyOf(tag.profile.writeLen)
        putU32(out, OFF_CRC, crc32Mpeg2(out, 5, out.size))
        return out
    }

    /** Construit les octets à écrire, exactement comme l'app officielle. */
    fun build(tag: TagData, s: Settings, unixTime: Long): ByteArray {
        val p = tag.profile
        if (s.address !in 1..512) throw CodecException("Adresse hors limites : ${s.address}")
        if (s.universe !in 0..32767) throw CodecException("Univers hors limites : ${s.universe}")
        if (s.mode !in p.modes.indices) throw CodecException("Mode ${s.mode} inconnu pour ${p.folder}")
        val out = tag.payload.copyOf(p.writeLen)
        putU32(out, OFF_TIME, unixTime and 0xFFFFFFFFL)
        out[OFF_WRITER] = 0xFF.toByte()
        putU16(out, OFF_ADDR, s.address)
        putU16(out, OFF_UNIV, s.universe)
        out[OFF_SIGNAL] = s.signal.code.toByte()
        out[p.modeOffset] = s.mode.toByte()
        putU32(out, OFF_CRC, crc32Mpeg2(out, 5, out.size))
        return out
    }
}
