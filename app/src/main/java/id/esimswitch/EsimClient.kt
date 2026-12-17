package id.esimswitch

import android.content.Context
import android.se.omapi.Channel
import android.se.omapi.SEService
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class ReaderInfo(val name: String, val present: Boolean)

data class EsimProfile(
    val iccid: String,
    val enabled: Boolean,
    val name: String,
    val provider: String,
    val nickname: String
)

data class Tlv(val tag: Int, val value: ByteArray)

/**
 * Klien LPA minimal (SGP.22 ES10c) lewat OMAPI ke ISD-R eUICC.
 * Dipakai untuk: daftar profil, enable, disable, delete.
 */
class EsimClient(private val ctx: Context) {

    private val exec = Executors.newSingleThreadExecutor()
    private var service: SEService? = null

    companion object {
        private val ISDR_AID = byteArrayOf(
            0xA0.toByte(), 0x00, 0x00, 0x05, 0x59, 0x10, 0x10,
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
            0x89.toByte(), 0x00, 0x00, 0x01, 0x00
        )
    }

    // ---------- koneksi ----------

    fun connect(timeoutMs: Long = 6000): List<ReaderInfo> {
        close()
        val latch = CountDownLatch(1)
        service = SEService(ctx, exec, SEService.OnConnectedListener { latch.countDown() })
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            throw IllegalStateException(
                "SEService tidak terhubung (timeout). ROM/HP mungkin tidak mengaktifkan OMAPI."
            )
        }
        return readers()
    }

    fun readers(): List<ReaderInfo> {
        val s = service ?: throw IllegalStateException("Belum terhubung ke SEService")
        return s.readers.map { ReaderInfo(it.name, it.isSecureElementPresent) }
    }

    fun close() {
        try { service?.shutdown() } catch (_: Throwable) {}
        service = null
    }

    // ---------- operasi profil ----------

    fun listProfiles(reader: String): List<EsimProfile> = withIsdr(reader) { ch ->
        val resp = storeData(ch, byteArrayOf(0xBF.toByte(), 0x2D, 0x00))
        val top = parseTlv(resp).firstOrNull { it.tag == 0xBF2D }
            ?: throw IllegalStateException("Respons tidak valid: ${hex(resp)}")
        val inner = parseTlv(top.value)
        val list = inner.firstOrNull { it.tag == 0xA0 }
            ?: throw IllegalStateException("Kartu menolak GetProfilesInfo: ${hex(top.value)}")

        parseTlv(list.value).filter { it.tag == 0xE3 }.map { e ->
            val f = parseTlv(e.value)
            fun str(t: Int) = f.firstOrNull { it.tag == t }?.value?.toString(Charsets.UTF_8) ?: ""
            val iccidBytes = f.firstOrNull { it.tag == 0x5A }?.value ?: ByteArray(0)
            val state = f.firstOrNull { it.tag == 0x9F70 }?.value?.lastOrNull()?.toInt() ?: 0
            EsimProfile(
                iccid = iccidToString(iccidBytes),
                enabled = state == 1,
                name = str(0x92),
                provider = str(0x91),
                nickname = str(0x90)
            )
        }
    }

    fun enable(reader: String, iccid: String): String =
        simpleOp(reader, 0xBF31, tlv(0xA0, tlv(0x5A, iccidToBytes(iccid))) + tlv(0x81, byteArrayOf(0xFF.toByte())),
            mapOf(0 to "Profil diaktifkan.", 1 to "ICCID tidak ditemukan.",
                2 to "Profil tidak dalam keadaan nonaktif.", 3 to "Ditolak oleh kebijakan profil.",
                5 to "Kartu sedang sibuk (CAT busy)."), refreshNote = true)

    fun disable(reader: String, iccid: String): String =
        simpleOp(reader, 0xBF32, tlv(0xA0, tlv(0x5A, iccidToBytes(iccid))) + tlv(0x81, byteArrayOf(0xFF.toByte())),
            mapOf(0 to "Profil dinonaktifkan.", 1 to "ICCID tidak ditemukan.",
                2 to "Profil tidak dalam keadaan aktif.", 3 to "Ditolak oleh kebijakan profil.",
                5 to "Kartu sedang sibuk (CAT busy)."), refreshNote = true)

    fun delete(reader: String, iccid: String): String =
        simpleOp(reader, 0xBF33, tlv(0x5A, iccidToBytes(iccid)),
            mapOf(0 to "Profil dihapus.", 1 to "ICCID tidak ditemukan.",
                2 to "Profil masih aktif, nonaktifkan dulu.", 3 to "Ditolak oleh kebijakan profil."),
            refreshNote = false)

    private fun simpleOp(
        reader: String, tag: Int, body: ByteArray,
        messages: Map<Int, String>, refreshNote: Boolean
    ): String {
        return try {
            withIsdr(reader) { ch ->
                val resp = storeData(ch, tlv(tag, body))
                val top = parseTlv(resp).firstOrNull { it.tag == tag }
                    ?: throw IllegalStateException("Respons tidak valid: ${hex(resp)}")
                val code = parseTlv(top.value).firstOrNull { it.tag == 0x80 }
                    ?.value?.lastOrNull()?.toInt() ?: -1
                messages[code] ?: "Kode hasil dari kartu: $code"
            }
        } catch (e: java.io.IOException) {
            if (refreshNote)
                "Perintah terkirim, tapi kartu tidak membalas (normal saat kartu refresh). Muat ulang daftar untuk memastikan."
            else throw e
        }
    }

    // ---------- OMAPI ----------

    private fun <T> withIsdr(readerName: String, block: (Channel) -> T): T {
        val s = service ?: throw IllegalStateException("Belum terhubung ke SEService")
        val reader = s.readers.firstOrNull { it.name == readerName }
            ?: throw IllegalStateException("Reader $readerName tidak ada")
        if (!reader.isSecureElementPresent)
            throw IllegalStateException("Reader $readerName: Secure Element tidak terdeteksi (kartu/adapter tidak terbaca)")

        val session = reader.openSession()
        try {
            val ch = try {
                session.openLogicalChannel(ISDR_AID)
            } catch (e: SecurityException) {
                throw IllegalStateException("Akses ke kartu ditolak: aturan akses (ARA) kartu tidak mengizinkan app ini.")
            } catch (e: NoSuchElementException) {
                throw IllegalStateException("ISD-R tidak ditemukan di kartu ini (bukan eUICC?).")
            } ?: throw IllegalStateException("Gagal membuka channel ke ISD-R (profil aktif bermasalah / kartu tidak merespons).")

            try {
                return block(ch)
            } finally {
                try { ch.close() } catch (_: Throwable) {}
            }
        } finally {
            try { session.close() } catch (_: Throwable) {}
        }
    }

    /** Kirim request ES10 lewat STORE DATA (dipecah per 255 byte). */
    private fun storeData(ch: Channel, request: ByteArray): ByteArray {
        var off = 0
        var blk = 0
        var result = ByteArray(0)
        while (true) {
            val n = minOf(255, request.size - off)
            val last = off + n >= request.size
            val head = byteArrayOf(
                0x80.toByte(), 0xE2.toByte(),
                if (last) 0x91.toByte() else 0x11.toByte(),
                blk.toByte(), n.toByte()
            )
            var apdu = head + request.copyOfRange(off, off + n)
            if (last) apdu += byteArrayOf(0x00)
            result = sendApdu(ch, apdu)
            off += n
            blk++
            if (last) break
        }
        return result
    }

    private fun sendApdu(ch: Channel, apdu: ByteArray): ByteArray {
        val buf = ByteArrayOutputStream()
        var resp = ch.transmit(apdu)
        while (true) {
            if (resp.size < 2) throw IllegalStateException("Respons APDU terlalu pendek")
            val sw1 = resp[resp.size - 2].toInt() and 0xFF
            val sw2 = resp[resp.size - 1].toInt() and 0xFF
            buf.write(resp, 0, resp.size - 2)
            if (sw1 == 0x61) {
                resp = ch.transmit(byteArrayOf(0x80.toByte(), 0xC0.toByte(), 0x00, 0x00, sw2.toByte()))
            } else if (sw1 == 0x90 && sw2 == 0x00) {
                break
            } else {
                throw IllegalStateException("Kartu membalas SW=%02X%02X".format(sw1, sw2))
            }
        }
        return buf.toByteArray()
    }

    // ---------- util TLV / ICCID ----------

    private fun tlv(tag: Int, value: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        if (tag > 0xFF) out.write(tag shr 8)
        out.write(tag and 0xFF)
        val l = value.size
        when {
            l < 0x80 -> out.write(l)
            l < 0x100 -> { out.write(0x81); out.write(l) }
            else -> { out.write(0x82); out.write(l shr 8); out.write(l and 0xFF) }
        }
        out.write(value)
        return out.toByteArray()
    }

    private fun parseTlv(d: ByteArray): List<Tlv> {
        val res = mutableListOf<Tlv>()
        var i = 0
        while (i < d.size) {
            var tag = d[i++].toInt() and 0xFF
            if ((tag and 0x1F) == 0x1F) {
                while (i < d.size) {
                    val b = d[i++].toInt() and 0xFF
                    tag = (tag shl 8) or b
                    if ((b and 0x80) == 0) break
                }
            }
            if (i >= d.size) break
            var len = d[i++].toInt() and 0xFF
            if (len >= 0x80) {
                val nb = len and 0x7F
                len = 0
                for (k in 0 until nb) {
                    if (i >= d.size) return res
                    len = (len shl 8) or (d[i++].toInt() and 0xFF)
                }
            }
            if (i + len > d.size) break
            res.add(Tlv(tag, d.copyOfRange(i, i + len)))
            i += len
        }
        return res
    }

    private fun iccidToString(b: ByteArray): String {
        val sb = StringBuilder()
        for (x in b) {
            val v = x.toInt() and 0xFF
            sb.append((v and 0x0F).toString(16))
            sb.append((v shr 4).toString(16))
        }
        return sb.toString().trimEnd('f', 'F')
    }

    private fun iccidToBytes(s: String): ByteArray {
        var d = s
        if (d.length % 2 != 0) d += "F"
        val out = ByteArray(d.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(d[i * 2 + 1], 16)
            val lo = Character.digit(d[i * 2], 16)
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02X".format(it) }
}
