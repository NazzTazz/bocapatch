package app.bocapatch

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.SnapshotStateMap
import org.json.JSONObject
import java.io.File

/** Les trois jeux de réglages. Le signal est imposé par le dataset. */
enum class Dataset(val label: String, val signal: Signal) {
    ARTNET("Art-Net", Signal.ARTNET),
    DMX("DMX filaire", Signal.DMX),
    WDMX("WDMX sans fil", Signal.WDMX),
}

/** Une ligne de table : réglages d'une machine (par "mon id") dans un dataset. */
data class TableRow(val universe: Int, val address: Int, val mode: Int)

/**
 * Données de l'app, persistées dans un seul fichier JSON lisible et éditable sur PC :
 * {
 *   "machines": { "4179:0001E2B5": 101, ... },
 *   "datasets": { "ARTNET": { "101": {"universe": 0, "address": 1, "mode": 1}, ... }, "DMX": {...}, "WDMX": {...} },
 *   "tags": { "<n° de série de la puce NFC>": "<dernier contenu valide, en hexa>" }
 * }
 */
class Store(private val file: File) {
    /** UID RDM -> mon id (101..120 spots, 201..216 washes). */
    val machines: SnapshotStateMap<String, Int> = mutableStateMapOf()
    val tables: Map<Dataset, SnapshotStateMap<Int, TableRow>> = Dataset.entries.associateWith { mutableStateMapOf<Int, TableRow>() }

    /** N° de série de la puce NFC -> dernier contenu valide (hexa). Sert à réparer un tag vide. */
    private val chips = HashMap<String, String>()

    @Synchronized
    fun cachedPayload(chip: String): ByteArray? =
        chips[chip]?.let { h -> ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() } }

    /** Mémorise le contenu valide d'une puce ; n'écrit le fichier que s'il a changé. */
    @Synchronized
    fun remember(chip: String, payload: ByteArray) {
        val h = payload.joinToString("") { "%02X".format(it) }
        if (chips[chip] != h) {
            chips[chip] = h
            save()
        }
    }

    fun table(ds: Dataset): SnapshotStateMap<Int, TableRow> = tables.getValue(ds)

    /** Associe un UID à un id. Un id ne désigne qu'une machine : l'ancienne association saute. */
    fun assign(uid: String, id: Int) {
        machines.entries.filter { it.value == id && it.key != uid }.forEach { machines.remove(it.key) }
        machines[uid] = id
        save()
    }

    fun uidOf(id: Int): String? = machines.entries.firstOrNull { it.value == id }?.key

    fun load() {
        if (file.exists()) runCatching { fromJson(JSONObject(file.readText())) } else seed()
    }

    /**
     * Plan maison, chargé au premier lancement.
     * Spots Stradale 101-120 : Standard (42 canaux), 10 par univers, univers décimaux 1 puis 2.
     * Washes Nando 201-216 : Basic (26 canaux), univers décimal 3.
     * Même plan en Art-Net et en DMX filaire ; le WDMX reste vide (réglage au cas par cas).
     */
    private fun seed() {
        val plan = mutableMapOf<Int, TableRow>()
        for (i in 0 until 20) plan[101 + i] = TableRow(universe = 1 + i / 10, address = 1 + 42 * (i % 10), mode = 1)
        for (i in 0 until 16) plan[201 + i] = TableRow(universe = 3, address = 1 + 26 * i, mode = 1)
        table(Dataset.ARTNET).putAll(plan)
        table(Dataset.DMX).putAll(plan)
    }

    @Synchronized
    fun save() {
        file.writeText(toJson().toString(2))
    }

    @Synchronized
    fun toJson(): JSONObject {
        val m = JSONObject()
        machines.toSortedMap().forEach { (uid, id) -> m.put(uid, id) }
        val d = JSONObject()
        for (ds in Dataset.entries) {
            val t = JSONObject()
            table(ds).toSortedMap().forEach { (id, r) ->
                t.put(id.toString(), JSONObject().put("universe", r.universe).put("address", r.address).put("mode", r.mode))
            }
            d.put(ds.name, t)
        }
        val t = JSONObject()
        chips.toSortedMap().forEach { (chip, hex) -> t.put(chip, hex) }
        return JSONObject().put("machines", m).put("datasets", d).put("tags", t)
    }

    /** Remplace tout le contenu. Lève une exception si le JSON est mal formé, sans rien modifier. */
    @Synchronized
    fun fromJson(o: JSONObject) {
        val newMachines = mutableMapOf<String, Int>()
        o.optJSONObject("machines")?.let { m -> m.keys().forEach { newMachines[it.uppercase()] = m.getInt(it) } }
        val newTables = Dataset.entries.associateWith { ds ->
            val rows = mutableMapOf<Int, TableRow>()
            o.optJSONObject("datasets")?.optJSONObject(ds.name)?.let { t ->
                t.keys().forEach { k ->
                    val r = t.getJSONObject(k)
                    rows[k.toInt()] = TableRow(r.getInt("universe"), r.getInt("address"), r.getInt("mode"))
                }
            }
            rows
        }
        // Les sauvegardes de tags ne sont remplacées que si le fichier en contient.
        o.optJSONObject("tags")?.let { t ->
            val newChips = HashMap<String, String>()
            t.keys().forEach { newChips[it] = t.getString(it) }
            chips.clear(); chips.putAll(newChips)
        }
        machines.clear(); machines.putAll(newMachines)
        for (ds in Dataset.entries) { table(ds).clear(); table(ds).putAll(newTables.getValue(ds)) }
    }
}
