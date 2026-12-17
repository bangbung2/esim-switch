package id.esimswitch

import android.app.Activity
import android.app.AlertDialog
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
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

        root.addView(TextView(this).apply {
            text = "eSIM Switch"
            textSize = 24f
        })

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

    private fun connect() {
        log("Menyambung ke Secure Element service…")
        listBox.removeAllViews()
        bg.execute {
            try {
                val r = client.connect()
                runOnUiThread {
                    readers = r
                    spinner.adapter = ArrayAdapter(
                        this, android.R.layout.simple_spinner_dropdown_item,
                        r.map { it.name + if (it.present) "" else " (kosong)" }
                    )
                    val pref = r.indexOfFirst { it.present && it.name.startsWith("SIM") }
                    if (pref >= 0) spinner.setSelection(pref)
                    if (r.isEmpty()) {
                        log("Tidak ada reader. Cek Diagnostik.")
                    } else {
                        loadProfiles()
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
                    log("GAGAL: ${e.message ?: e.javaClass.simpleName}")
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

    private fun showDiagnostics() {
        val sb = StringBuilder()
        sb.appendLine("HP: ${Build.MANUFACTURER} ${Build.MODEL}")
        sb.appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        sb.appendLine()
        val feats = listOf(
            "android.hardware.se.omapi.uicc" to "OMAPI UICC (SIM)",
            "android.hardware.se.omapi.ese" to "OMAPI eSE",
            "android.hardware.se.omapi.sd" to "OMAPI SD"
        )
        for ((f, label) in feats) sb.appendLine("$label: ${if (packageManager.hasSystemFeature(f)) "ada" else "TIDAK ada"}")
        sb.appendLine()
        if (readers.isEmpty()) sb.appendLine("Reader: (tidak ada)")
        for (r in readers) sb.appendLine("Reader ${r.name}: ${if (r.present) "kartu terdeteksi" else "kosong"}")
        sb.appendLine()
        if (!packageManager.hasSystemFeature("android.hardware.se.omapi.uicc")) {
            sb.appendLine("Catatan: ROM tidak mengekspos SIM lewat OMAPI. App apa pun tidak bisa mengakses adapter; pakai card reader USB + PC.")
        } else if (readers.none { it.present && it.name.startsWith("SIM") }) {
            sb.appendLine("Catatan: reader SIM kosong. Pasang ulang adapter, coba slot lain, restart HP.")
        }
        AlertDialog.Builder(this).setTitle("Diagnostik").setMessage(sb.toString())
            .setPositiveButton("OK", null).show()
    }
}
