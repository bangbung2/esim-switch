package id.esimswitch

import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import java.security.MessageDigest
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private lateinit var client: EsimClient
    private val bg = Executors.newSingleThreadExecutor()
    private lateinit var status: TextView
    private lateinit var spinner: Spinner
    private lateinit var listBox: LinearLayout
    private var readers: List<ReaderInfo> = emptyList()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        client = EsimClient(applicationContext)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(24), dp(16), dp(16))
        }

        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        header.addView(android.widget.ImageView(this).apply {
            setImageResource(R.drawable.ic_launcher_foreground)
            setBackgroundColor(0xFF1565C0.toInt())
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        header.addView(TextView(this).apply {
            text = "  eSIM Switch"
            textSize = 24f
            gravity = android.view.Gravity.CENTER_VERTICAL
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)))
        root.addView(header)

        status = TextView(this).apply {
            textSize = 13f
            setPadding(0, dp(8), 0, dp(8))
        }
        root.addView(status)

        spinner = Spinner(this)
        root.addView(spinner)

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(Button(this).apply {
            text = "Sambung & muat"
            setOnClickListener { connect() }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(Button(this).apply {
            text = "Muat reader ini"
            setOnClickListener { loadProfiles() }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(Button(this).apply {
            text = "Diagnostik"
            setOnClickListener { showDiagnostics() }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(row)

        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(listBox)

        setContentView(ScrollView(this).apply { addView(root) })
        connect()
    }

    override fun onDestroy() {
        client.close()
        super.onDestroy()
    }

    private fun log(msg: String) { status.text = msg }

    private fun selectedReader(): String? =
        readers.getOrNull(spinner.selectedItemPosition)?.name

    /** Sambung, lalu coba SEMUA reader yang ada kartunya; pakai yang pertama berhasil. */
    private fun connect() {
        log("Menyambung ke Secure Element service…")
        listBox.removeAllViews()
        bg.execute {
            try {
                val r = client.connect()
                val tried = r.filter { it.present }.map { rd ->
                    rd.name to runCatching { client.listProfiles(rd.name) }
                }
                val ok = tried.firstOrNull { it.second.isSuccess }
                runOnUiThread {
                    readers = r
                    spinner.adapter = ArrayAdapter(
                        this, android.R.layout.simple_spinner_dropdown_item,
                        r.map { it.name + if (it.present) "" else " (kosong)" }
                    )
                    if (ok != null) {
                        val idx = r.indexOfFirst { it.name == ok.first }
                        if (idx >= 0) spinner.setSelection(idx)
                        val p = ok.second.getOrThrow()
                        render(ok.first, p)
                        log(if (p.isEmpty()) "Tidak ada profil di ${ok.first}." else "${p.size} profil ditemukan di ${ok.first}.")
                    } else if (tried.isEmpty()) {
                        log("Tidak ada reader dengan kartu. Cek Diagnostik.")
                    } else {
                        log(tried.joinToString("\n") { (n, res) ->
                            "$n: ${res.exceptionOrNull()?.message ?: "?"}"
                        })
                    }
                }
            } catch (e: Throwable) {
                runOnUiThread { log("GAGAL: ${e.message ?: e.javaClass.simpleName}") }
            }
        }
    }

    private fun loadProfiles() {
        val name = selectedReader() ?: return
        log("Membaca profil dari $name…")
        bg.execute {
            try {
                val p = client.listProfiles(name)
                runOnUiThread {
                    render(name, p)
                    log(if (p.isEmpty()) "Tidak ada profil di kartu." else "${p.size} profil ditemukan di $name.")
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    listBox.removeAllViews()
                    log("$name → GAGAL: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        }
    }

    private fun render(reader: String, profiles: List<EsimProfile>) {
        listBox.removeAllViews()
        for (p in profiles) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(8), dp(12), dp(8), dp(12))
            }
            val title = p.nickname.ifBlank { p.name.ifBlank { p.provider.ifBlank { "(tanpa nama)" } } }
            card.addView(TextView(this).apply {
                text = title + if (p.enabled) "   ● AKTIF" else "   ○ nonaktif"
                textSize = 17f
            })
            card.addView(TextView(this).apply {
                text = "Operator: ${p.provider.ifBlank { "-" }}\nICCID: ${p.iccid}"
                textSize = 13f
            })
            val btns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            if (p.enabled) {
                btns.addView(Button(this).apply {
                    text = "Nonaktifkan"
                    setOnClickListener { doOp("Menonaktifkan…") { client.disable(reader, p.iccid) } }
                })
            } else {
                btns.addView(Button(this).apply {
                    text = "Aktifkan"
                    setOnClickListener { doOp("Mengaktifkan…") { client.enable(reader, p.iccid) } }
                })
                btns.addView(Button(this).apply {
                    text = "Hapus"
                    setOnClickListener {
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("Hapus profil?")
                            .setMessage("$title\n${p.iccid}\n\nProfil yang dihapus tidak bisa dikembalikan.")
                            .setPositiveButton("Hapus") { _, _ ->
                                doOp("Menghapus…") { client.delete(reader, p.iccid) }
                            }
                            .setNegativeButton("Batal", null)
                            .show()
                    }
                })
            }
            card.addView(btns)
            listBox.addView(card)
        }
    }

    private fun doOp(label: String, block: () -> String) {
        log(label)
        bg.execute {
            val msg = try { block() } catch (e: Throwable) { "GAGAL: ${e.message ?: e.javaClass.simpleName}" }
            runOnUiThread { log(msg); loadProfiles() }
        }
    }

    private fun certHashes(): String {
        return try {
            val pi = packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            val bytes = pi.signingInfo!!.apkContentsSigners[0].toByteArray()
            fun h(alg: String) = MessageDigest.getInstance(alg).digest(bytes)
                .joinToString("") { "%02X".format(it) }
            "SHA-1:\n${h("SHA-1")}\n\nSHA-256:\n${h("SHA-256")}"
        } catch (e: Throwable) {
            "(gagal membaca: ${e.message})"
        }
    }

    private fun showDiagnostics() {
        log("Menjalankan diagnostik…")
        bg.execute {
            val probe = StringBuilder()
            try {
                val r = client.readers()
                if (r.isEmpty()) probe.appendLine("Reader: (tidak ada)")
                for (rd in r) {
                    if (!rd.present) { probe.appendLine("${rd.name}: kosong"); continue }
                    val res = runCatching { client.listProfiles(rd.name) }
                    probe.appendLine(
                        "${rd.name}: " + (res.getOrNull()?.let { "OK, ${it.size} profil" }
                            ?: "GAGAL — ${res.exceptionOrNull()?.message}")
                    )
                }
            } catch (e: Throwable) {
                probe.appendLine("Reader: gagal (${e.message})")
            }

            val sb = StringBuilder()
            sb.appendLine("HP: ${Build.MANUFACTURER} ${Build.MODEL}")
            sb.appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            sb.appendLine()
            for ((f, label) in listOf(
                "android.hardware.se.omapi.uicc" to "OMAPI UICC (SIM)",
                "android.hardware.se.omapi.ese" to "OMAPI eSE"
            )) sb.appendLine("$label: ${if (packageManager.hasSystemFeature(f)) "ada" else "TIDAK ada"}")
            sb.appendLine()
            sb.appendLine("Uji per reader:")
            sb.append(probe)
            sb.appendLine()
            sb.appendLine("Hash tanda tangan app ini (untuk whitelist ARA kartu):")
            sb.appendLine(certHashes())
            runOnUiThread {
                log("Diagnostik selesai.")
                AlertDialog.Builder(this).setTitle("Diagnostik").setMessage(sb.toString())
                    .setPositiveButton("OK", null).show()
            }
        }
    }
}
