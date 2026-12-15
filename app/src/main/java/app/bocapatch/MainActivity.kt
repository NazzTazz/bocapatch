package app.bocapatch

import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject
import android.nfc.tech.Ndef
import java.io.File
import java.io.IOException

private sealed interface Screen {
    data object Home : Screen
    data class Scan(val ds: Dataset) : Screen
    data class Tables(val ds: Dataset) : Screen
    data object Manual : Screen
}

private sealed interface Outcome {
    data object Idle : Outcome
    data class Ok(val id: Int, val detail: String) : Outcome
    /** La machine avait déjà les bons réglages : rien n'a été écrit. */
    data class Same(val id: Int, val detail: String) : Outcome
    data class Error(val id: Int?, val message: String) : Outcome
    data class Info(val message: String) : Outcome
}

/** Machine lue en mode manuel, avec les valeurs en cours d'édition. */
private data class ManualEdit(
    val uid: String,
    val id: Int?,
    val profile: Profile,
    val address: String,
    val universe: String,
    val signal: Signal,
    val mode: Int,
    val armed: Boolean = false,
)

private val GREEN = Color(0xFF1B8E3A)
private val RED = Color(0xFFB3261E)
private val BLUE = Color(0xFF1565C0)

class MainActivity : ComponentActivity(), NfcAdapter.ReaderCallback {

    private var nfc: NfcAdapter? = null
    private lateinit var store: Store

    private var screen by mutableStateOf<Screen>(Screen.Home)
    private var outcome by mutableStateOf<Outcome>(Outcome.Idle)
    private var unknownUid by mutableStateOf<String?>(null)   // UID scanné sans id connu
    private var manual by mutableStateOf<ManualEdit?>(null)
    private val done = mutableStateListOf<Int>()              // ids traités depuis l'entrée dans l'écran de scan

    private val exporter = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) runCatching {
            contentResolver.openOutputStream(uri)?.use { it.write(store.toJson().toString(2).toByteArray()) }
        }.onFailure { outcome = Outcome.Error(null, "Export : ${it.message}") }
    }

    private val importer = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runCatching {
            val text = contentResolver.openInputStream(uri)?.use { it.readBytes().decodeToString() } ?: error("fichier illisible")
            store.fromJson(JSONObject(text))
            store.save()
        }.onFailure { outcome = Outcome.Error(null, "Import : ${it.message}") }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        nfc = NfcAdapter.getDefaultAdapter(this)
        store = Store(File(filesDir, "bocapatch.json")).also { it.load() }
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    BackHandler(enabled = screen != Screen.Home) { go(Screen.Home) }
                    when (val s = screen) {
                        Screen.Home -> HomeScreen()
                        is Screen.Scan -> ScanScreen(s.ds)
                        is Screen.Tables -> TablesScreen(s.ds)
                        Screen.Manual -> ManualScreen()
                    }
                }
            }
        }
    }

    private fun go(s: Screen) {
        outcome = Outcome.Idle
        unknownUid = null
        manual = null
        done.clear()
        screen = s
    }

    // ------------------------------------------------------------------ NFC

    override fun onResume() {
        super.onResume()
        nfc?.enableReaderMode(
            this, this,
            NfcAdapter.FLAG_READER_NFC_V or NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS, null,
        )
    }

    override fun onPause() {
        super.onPause()
        nfc?.disableReaderMode(this)
    }

    /** Appelé hors du thread UI à chaque machine présentée. */
    override fun onTagDiscovered(tag: Tag) {
        val result: Outcome = try {
            when (val s = screen) {
                is Screen.Scan -> pushDataset(tag, s.ds)
                Screen.Manual -> manualTag(tag)
                else -> return
            }
        } catch (e: Exception) {
            Outcome.Error(null, e.message ?: e.javaClass.simpleName)
        }
        runOnUiThread {
            outcome = result
            val doneId = (result as? Outcome.Ok)?.id ?: (result as? Outcome.Same)?.id
            if (doneId != null && doneId !in done) done.add(doneId)
        }
        buzz(result)
    }

    /** Contenu d'une machine ; [repaired] = tag trouvé vide, contenu repris de la dernière sauvegarde. */
    private class Loaded(val data: TagData, val repaired: Boolean)

    private fun chipId(tag: Tag): String = tag.id.joinToString("") { "%02X".format(it) }

    /**
     * Lit la machine et met à jour sa sauvegarde. Si le tag est vide (écriture interrompue),
     * repart du dernier contenu valide connu pour cette puce.
     */
    private fun load(tag: Tag, ndef: Ndef): Loaded = try {
        val data = Codec.parse(NfcIo.read(ndef))
        store.remember(chipId(tag), Codec.snapshot(data))
        Loaded(data, false)
    } catch (e: EmptyTagException) {
        val saved = store.cachedPayload(chipId(tag))
            ?: throw IOException("Tag vide, machine jamais scannée : allumez-la puis rescannez")
        Loaded(Codec.parse(saved), true)
    }

    /** Mode chaîne : applique le dataset choisi à la machine scannée. */
    private fun pushDataset(tag: Tag, ds: Dataset): Outcome = NfcIo.session(tag) { ndef ->
        val loaded = load(tag, ndef)
        val data = loaded.data
        val id = store.machines[data.uid]
        if (id == null) {
            runOnUiThread { unknownUid = data.uid }
            return@session Outcome.Info("Machine inconnue")
        }
        try {
            // Sans ligne dans la table, seul le signal change : adresse, univers et mode restent ceux de la machine.
            val row = store.table(ds)[id]
            val cur = data.settings
            val target = Settings(row?.address ?: cur.address, row?.universe ?: cur.universe, ds.signal, row?.mode ?: cur.mode)
            if (target == cur && !loaded.repaired) return@session Outcome.Same(id, describe(data.profile, cur))
            val out = Codec.build(data, target, System.currentTimeMillis() / 1000)
            NfcIo.writeVerified(ndef, out)
            store.remember(chipId(tag), out)
            Outcome.Ok(id, (if (loaded.repaired) "Tag réparé · " else "") + describe(data.profile, target))
        } catch (e: Exception) {
            Outcome.Error(id, e.message ?: e.javaClass.simpleName)
        }
    }

    /** Mode manuel : premier scan = lecture, puis écriture au scan suivant une fois armé. */
    private fun manualTag(tag: Tag): Outcome = NfcIo.session(tag) { ndef ->
        val loaded = load(tag, ndef)
        val data = loaded.data
        val id = store.machines[data.uid]
        val edit = manual
        if (edit == null || !edit.armed) {
            val s = data.settings
            runOnUiThread {
                manual = ManualEdit(data.uid, id, data.profile, s.address.toString(), s.universe.toString(), s.signal, s.mode)
            }
            return@session Outcome.Info(
                (if (loaded.repaired) "Tag vide, dernières valeurs connues : " else "Lu : ") + describe(data.profile, s)
            )
        }
        if (edit.uid != data.uid) return@session Outcome.Error(id, "Ce n'est pas la machine lue (${edit.uid})")
        try {
            val target = Settings(
                edit.address.toIntOrNull() ?: throw CodecException("Adresse invalide"),
                edit.universe.toIntOrNull() ?: throw CodecException("Univers invalide"),
                edit.signal, edit.mode,
            )
            if (target == data.settings && !loaded.repaired) {
                runOnUiThread { manual = edit.copy(armed = false) }
                return@session Outcome.Same(id ?: 0, describe(data.profile, target))
            }
            val out = Codec.build(data, target, System.currentTimeMillis() / 1000)
            NfcIo.writeVerified(ndef, out)
            store.remember(chipId(tag), out)
            runOnUiThread { manual = edit.copy(armed = false) }
            Outcome.Ok(id ?: 0, (if (loaded.repaired) "Tag réparé · " else "") + describe(data.profile, target))
        } catch (e: Exception) {
            Outcome.Error(id, e.message ?: e.javaClass.simpleName)
        }
    }

    private fun describe(p: Profile, s: Settings) =
        "${s.signal.label} · U${s.universe} · ${s.address} · ${p.modes.getOrElse(s.mode) { "mode ${s.mode}" }}"

    private fun buzz(o: Outcome) {
        val v = getSystemService(Vibrator::class.java) ?: return
        v.vibrate(
            when (o) {
                is Outcome.Ok -> VibrationEffect.createOneShot(60, VibrationEffect.DEFAULT_AMPLITUDE)
                is Outcome.Same -> VibrationEffect.createWaveform(longArrayOf(0, 30, 60, 30), -1)
                is Outcome.Error -> VibrationEffect.createWaveform(longArrayOf(0, 150, 100, 150, 100, 300), -1)
                else -> VibrationEffect.createWaveform(longArrayOf(0, 40, 80, 40), -1)
            }
        )
    }

    // ------------------------------------------------------------------- UI

    @Composable
    private fun HomeScreen() {
        Column(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Bocapatch", fontSize = 28.sp, fontWeight = FontWeight.Bold)
            Text("${store.machines.size} machines connues" + if (nfc == null) " · NFC indisponible" else "")
            (outcome as? Outcome.Error)?.let { Text(it.message, color = RED) }
            Spacer(Modifier.height(8.dp))
            for (ds in Dataset.entries) {
                Button(onClick = { go(Screen.Scan(ds)) }, modifier = Modifier.fillMaxWidth().height(72.dp)) {
                    Text(ds.label, fontSize = 22.sp)
                }
            }
            OutlinedButton(onClick = { go(Screen.Manual) }, modifier = Modifier.fillMaxWidth()) { Text("Réglage manuel") }
            Spacer(Modifier.height(8.dp))
            Text("Tables")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (ds in Dataset.entries) OutlinedButton(onClick = { go(Screen.Tables(ds)) }) { Text(ds.signal.label) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { exporter.launch("bocapatch.json") }) { Text("Exporter") }
                TextButton(onClick = { importer.launch(arrayOf("application/json", "text/plain", "*/*")) }) { Text("Importer") }
            }
        }
    }

    @Composable
    private fun ScanScreen(ds: Dataset) {
        val o = outcome
        val bg = when (o) {
            is Outcome.Ok -> GREEN
            is Outcome.Same -> BLUE
            is Outcome.Error -> RED
            else -> MaterialTheme.colorScheme.surface
        }
        Box(Modifier.fillMaxSize().background(bg).padding(20.dp)) {
            Column(Modifier.align(Alignment.TopCenter), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(ds.label, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                Text("${done.size} machine(s) faite(s)")
            }
            Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                when (o) {
                    is Outcome.Ok -> { BigId(o.id); Text(o.detail, fontSize = 18.sp, textAlign = TextAlign.Center) }
                    is Outcome.Same -> {
                        BigId(o.id)
                        Text("Déjà configurée", fontSize = 20.sp, fontWeight = FontWeight.Bold)
                        Text(o.detail, fontSize = 18.sp, textAlign = TextAlign.Center)
                    }
                    is Outcome.Error -> {
                        if (o.id != null) BigId(o.id)
                        Text(o.message, fontSize = 20.sp, textAlign = TextAlign.Center)
                    }
                    is Outcome.Info -> Text(o.message, fontSize = 22.sp, textAlign = TextAlign.Center)
                    Outcome.Idle -> Text("Scannez une machine", fontSize = 22.sp)
                }
            }
        }
        unknownUid?.let { uid ->
            AskIdDialog(
                uid = uid,
                onDismiss = { unknownUid = null },
                onConfirm = { id ->
                    store.assign(uid, id)
                    unknownUid = null
                    outcome = Outcome.Info("Machine $id enregistrée.\nRescannez-la pour écrire.")
                },
            )
        }
    }

    @Composable
    private fun BigId(id: Int) {
        Text(if (id == 0) "?" else id.toString(), fontSize = 120.sp, fontWeight = FontWeight.Black, color = Color.White)
    }

    @Composable
    private fun AskIdDialog(uid: String, onDismiss: () -> Unit, onConfirm: (Int) -> Unit) {
        var text by remember(uid) { mutableStateOf("") }
        val id = text.toIntOrNull()
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Machine inconnue") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("UID $uid")
                    NumberField("Mon id (101-120, 201-216)", text) { text = it }
                    if (id != null) store.uidOf(id)?.let { Text("L'id $id est déjà pris par $it : il sera réaffecté.", color = RED) }
                }
            },
            confirmButton = { TextButton(enabled = id != null && id > 0, onClick = { onConfirm(id!!) }) { Text("Enregistrer") } },
            dismissButton = { TextButton(onClick = onDismiss) { Text("Annuler") } },
        )
    }

    @Composable
    private fun NumberField(label: String, value: String, onChange: (String) -> Unit) {
        OutlinedTextField(
            value = value,
            onValueChange = { s -> onChange(s.filter { it.isDigit() }.take(5)) },
            label = { Text(label) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        )
    }

    @Composable
    private fun TablesScreen(ds: Dataset) {
        val table = store.table(ds)
        var editing by remember { mutableStateOf<Int?>(null) }
        val ids = ((101..120) + (201..216) + table.keys + store.machines.values).distinct().sorted()
        Column(Modifier.fillMaxSize().padding(16.dp)) {
            Text("Table ${ds.label}", fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Text("Sans ligne, seul le signal est changé.", fontSize = 13.sp)
            Spacer(Modifier.height(8.dp))
            LazyColumn {
                items(ids, key = { it }) { id ->
                    val row = table[id]
                    Row(
                        Modifier.fillMaxWidth().clickable { editing = id }.padding(vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("$id" + if (store.uidOf(id) != null) "  ●" else "", fontWeight = FontWeight.Bold)
                        Text(
                            if (row == null) "—"
                            else "U${row.universe} · ${row.address} · " +
                                (Profiles.forId(id)?.modes?.getOrNull(row.mode) ?: "mode ${row.mode}")
                        )
                    }
                    HorizontalDivider()
                }
            }
        }
        editing?.let { id ->
            RowDialog(id, table[id], onDismiss = { editing = null }, onSave = { row ->
                if (row == null) table.remove(id) else table[id] = row
                store.save()
                editing = null
            })
        }
    }

    @Composable
    private fun RowDialog(id: Int, row: TableRow?, onDismiss: () -> Unit, onSave: (TableRow?) -> Unit) {
        var universe by remember(id) { mutableStateOf((row?.universe ?: 0).toString()) }
        var address by remember(id) { mutableStateOf((row?.address ?: 1).toString()) }
        var mode by remember(id) { mutableStateOf(row?.mode ?: 0) }
        val modes = Profiles.forId(id)?.modes
        val u = universe.toIntOrNull()
        val a = address.toIntOrNull()
        val valid = u != null && u in 0..32767 && a != null && a in 1..512
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Machine $id") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    store.uidOf(id)?.let { Text("UID $it", fontSize = 13.sp) }
                    NumberField("Univers (0-32767)", universe) { universe = it }
                    NumberField("Adresse (1-512)", address) { address = it }
                    ModeButton(modes, mode) { mode = it }
                    if (row != null) TextButton(onClick = { onSave(null) }) { Text("Supprimer la ligne", color = RED) }
                }
            },
            confirmButton = { TextButton(enabled = valid, onClick = { onSave(TableRow(u!!, a!!, mode)) }) { Text("OK") } },
            dismissButton = { TextButton(onClick = onDismiss) { Text("Annuler") } },
        )
    }

    /** Bouton qui fait défiler les modes du modèle (ou un index brut si le modèle est inconnu). */
    @Composable
    private fun ModeButton(modes: List<String>?, mode: Int, onChange: (Int) -> Unit) {
        val count = modes?.size ?: 8
        OutlinedButton(onClick = { onChange((mode + 1) % count) }) {
            Text("Mode : " + (modes?.getOrNull(mode) ?: "index $mode"))
        }
    }

    @Composable
    private fun ManualScreen() {
        val o = outcome
        val bg = when (o) {
            is Outcome.Ok -> GREEN
            is Outcome.Same -> BLUE
            is Outcome.Error -> RED
            else -> MaterialTheme.colorScheme.surface
        }
        val m = manual
        Column(
            Modifier.fillMaxSize().background(bg).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Réglage manuel", fontSize = 24.sp, fontWeight = FontWeight.Bold)
            if (m == null) {
                Text("Scannez une machine pour lire ses réglages.", fontSize = 18.sp)
            } else {
                Text("${m.id ?: "id inconnu"} · ${m.profile.folder}", fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Text(m.uid, fontSize = 13.sp)
                NumberField("Adresse (1-512)", m.address) { manual = m.copy(address = it, armed = false) }
                NumberField("Univers (0-32767)", m.universe) { manual = m.copy(universe = it, armed = false) }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (s in Signal.entries) {
                        FilterChip(
                            selected = m.signal == s,
                            onClick = { manual = m.copy(signal = s, armed = false) },
                            label = { Text(s.label) },
                        )
                    }
                }
                ModeButton(m.profile.modes, m.mode) { manual = m.copy(mode = it, armed = false) }
                Button(
                    onClick = { manual = m.copy(armed = !m.armed); outcome = Outcome.Idle },
                    modifier = Modifier.fillMaxWidth().height(64.dp),
                ) {
                    Text(if (m.armed) "Armé : rescannez la machine" else "Écrire au prochain scan", fontSize = 18.sp)
                }
            }
            when (o) {
                is Outcome.Ok -> Text("Écrit et relu : ${o.detail}", fontSize = 18.sp)
                is Outcome.Same -> Text("Déjà configurée, rien écrit : ${o.detail}", fontSize = 18.sp)
                is Outcome.Error -> Text(o.message, fontSize = 18.sp)
                is Outcome.Info -> Text(o.message)
                Outcome.Idle -> {}
            }
        }
    }
}
