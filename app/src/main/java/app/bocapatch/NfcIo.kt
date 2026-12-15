package app.bocapatch

import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.Tag
import android.nfc.tech.Ndef
import java.io.IOException

/** Le tag ne contient aucun enregistrement (écriture interrompue, le plus souvent). */
class EmptyTagException : IOException("Tag vide : rescannez sans bouger le téléphone")

/** Lecture / écriture de l'enregistrement NDEF des machines. */
object NfcIo {
    private const val MIME = "application/octet-stream"

    /** Ouvre le tag, exécute [block], referme toujours. */
    inline fun <T> session(tag: Tag, block: (Ndef) -> T): T {
        val ndef = Ndef.get(tag) ?: throw IOException("Tag non NDEF")
        ndef.connect()
        try {
            return block(ndef)
        } finally {
            runCatching { ndef.close() }
        }
    }

    /** Relit réellement le tag (pas le cache Android). */
    fun read(ndef: Ndef): ByteArray {
        val msg = ndef.ndefMessage ?: throw EmptyTagException()
        if (msg.records.all { it.tnf == NdefRecord.TNF_EMPTY }) throw EmptyTagException()
        val rec = msg.records.firstOrNull {
            it.tnf == NdefRecord.TNF_MIME_MEDIA && String(it.type, Charsets.US_ASCII) == MIME
        } ?: throw IOException("Pas d'enregistrement Ayrton")
        return rec.payload
    }

    fun write(ndef: Ndef, payload: ByteArray) {
        if (!ndef.isWritable) throw IOException("Tag protégé en écriture")
        val rec = NdefRecord(NdefRecord.TNF_MIME_MEDIA, MIME.toByteArray(Charsets.US_ASCII), ByteArray(0), payload)
        ndef.writeNdefMessage(NdefMessage(arrayOf(rec)))
    }

    /** Écrit puis relit : lève une exception si le tag ne contient pas exactement ce qu'on a voulu écrire. */
    fun writeVerified(ndef: Ndef, payload: ByteArray) {
        write(ndef, payload)
        if (!read(ndef).contentEquals(payload)) throw IOException("Relecture différente de l'écriture")
    }
}
