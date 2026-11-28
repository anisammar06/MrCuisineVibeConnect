package app.toque.media

import android.content.Context
import android.net.wifi.WifiManager
import app.toque.Prefs
import app.toque.ToqueApp
import app.toque.assistant.Inbox
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Le robot se déclare comme une IMPRIMANTE sur le Wi-Fi (IPP, annoncée en mDNS comme AirPrint
 * et IPP Everywhere). Depuis n'importe quel téléphone — iPhone ou Android, sans appli ni code —
 * « Partager › Imprimer › Robot cuisine » envoie la page (recette) en PDF au robot, que l'assistant analyse.
 * Rien n'est imprimé : le document est reçu, enregistré et transmis à l'assistant.
 */
object RobotPrinter {
    const val PORT = 8631
    private const val PATH = "/ipp/print"

    @Volatile private var server: ServerSocket? = null
    @Volatile private var mdns: Mdns? = null
    private var lock: WifiManager.MulticastLock? = null
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "toque-imprimante").apply { isDaemon = true } }
    private val jobIds = AtomicInteger(1)
    @Volatile private var opLog = 0
    private val started = System.currentTimeMillis()

    fun name(c: Context): String = "Robot cuisine – " + Prefs(c).assistantName.replaceFirstChar { it.uppercase() }

    @Synchronized
    fun start(c: Context) {
        if (server != null) return
        val app = c.applicationContext
        val ip = Received.localIp()
        if (ip.isEmpty()) return
        val socket = try {
            ServerSocket(PORT)
        } catch (e: Exception) {
            ToqueApp.of(app).log.write("imprimante", "port $PORT indisponible : $e")
            return
        }
        server = socket
        Thread({
            while (!socket.isClosed) {
                val client = try { socket.accept() } catch (_: Exception) { break }
                pool.execute { serve(app, client) }
            }
        }, "toque-imprimante-ecoute").start()
        // Annonce mDNS, avec les sous-types « _universal » (AirPrint, iPhone) et « _print » (IPP Everywhere, Android).
        Thread({
            try {
                val wifi = app.getSystemService(Context.WIFI_SERVICE) as WifiManager
                lock = wifi.createMulticastLock("toque-imprimante").apply { setReferenceCounted(false); acquire() }

                val txt = linkedMapOf(
                    "txtvers" to "1", "qtotal" to "1", "rp" to PATH.trimStart('/'),
                    "ty" to "Robot cuisine Toque", "product" to "(Robot cuisine Toque)", "note" to "Cuisine",
                    "pdl" to "application/pdf,image/pwg-raster,image/jpeg,image/urf",
                    "URF" to "V1.4,CP1,W8,SRGB24,RS300,DM1",
                    "Color" to "T", "Duplex" to "F", "Copies" to "F", "kind" to "document,photo",
                    "printer-state" to "3", "printer-type" to "0x3006", "UUID" to uuid(app),
                    "TLS" to "", "adminurl" to "http://$ip:${ReceiverService.PORT}/",
                ).filterValues { it.isNotEmpty() }
                mdns = Mdns(ip, "robot-cuisine", name(app), "_ipp._tcp", listOf("_universal", "_print"), PORT, txt).also { it.start() }
                ToqueApp.of(app).log.write("imprimante", "« ${name(app)} » annoncée sur $ip:$PORT")
            } catch (e: Exception) {
                ToqueApp.of(app).log.write("imprimante", "annonce impossible : $e")
            }
        }, "toque-imprimante-mdns").start()
    }

    @Synchronized
    fun stop() {
        try { mdns?.stop() } catch (_: Exception) {}
        mdns = null
        try { lock?.release() } catch (_: Exception) {}
        lock = null
        try { server?.close() } catch (_: Exception) {}
        server = null
    }

    private fun uuid(c: Context): String {
        val p = c.getSharedPreferences("imprimante", Context.MODE_PRIVATE)
        return p.getString("uuid", null) ?: UUID.randomUUID().toString().also { p.edit().putString("uuid", it).apply() }
    }

    // ------------------------------------------------------------------ HTTP (connexions persistantes, corps « chunked »)

    private fun serve(c: Context, s: Socket) {
        try {
            s.soTimeout = 120_000
            val input = BufferedInputStream(s.getInputStream())
            val out = s.getOutputStream()
            while (true) {
                val first = line(input) ?: break
                if (first.isEmpty()) continue
                val parts = first.split(' ')
                val headers = HashMap<String, String>()
                while (true) {
                    val l = line(input) ?: break
                    if (l.isEmpty()) break
                    val i = l.indexOf(':')
                    if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
                }
                if (headers["expect"]?.lowercase() == "100-continue") {
                    out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray()); out.flush()
                }
                val body = when {
                    headers["transfer-encoding"]?.lowercase()?.contains("chunked") == true -> chunked(input)
                    else -> fixed(input, headers["content-length"]?.toIntOrNull() ?: 0)
                }
                val method = parts.getOrNull(0).orEmpty()
                if (method == "POST" && headers["content-type"]?.startsWith("application/ipp") == true) {
                    val ip = (s.inetAddress?.hostAddress ?: "").removePrefix("::ffff:")
                    val resp = ipp(c, body, ip)
                    send(out, "application/ipp", resp)
                } else {
                    send(out, "text/html; charset=utf-8", ("<html><body><h1>${name(c)}</h1><p>Imprimez une recette vers ce robot : " +
                        "l'assistant l'analyse et vous propose de l'ajouter.</p></body></html>").toByteArray())
                }
                if (headers["connection"]?.lowercase() == "close") break
            }
        } catch (_: Exception) {
        } finally {
            try { s.close() } catch (_: Exception) {}
        }
    }

    private fun send(out: OutputStream, type: String, body: ByteArray) {
        out.write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nConnection: keep-alive\r\n\r\n".toByteArray())
        out.write(body)
        out.flush()
    }

    private fun line(input: InputStream): String? {
        val b = ByteArrayOutputStream()
        while (true) {
            val ch = input.read()
            if (ch < 0) return if (b.size() == 0) null else b.toString("UTF-8")
            if (ch == '\n'.code) break
            if (ch != '\r'.code) b.write(ch)
            if (b.size() > 8192) break
        }
        return b.toString("UTF-8")
    }

    private const val MAX = 40 * 1024 * 1024

    private fun fixed(input: InputStream, n: Int): ByteArray {
        if (n > MAX) throw EOFException("trop gros")
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val k = input.read(buf, off, n - off)
            if (k < 0) throw EOFException()
            off += k
        }
        return buf
    }

    private fun chunked(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val size = (line(input) ?: throw EOFException()).substringBefore(';').trim().toIntOrNull(16) ?: throw EOFException("bloc illisible")
            if (size == 0) {
                while (true) { val t = line(input) ?: break; if (t.isEmpty()) break }
                break
            }
            if (out.size() + size > MAX) throw EOFException("trop gros")
            out.write(fixed(input, size))
            line(input)
        }
        return out.toByteArray()
    }

    // ------------------------------------------------------------------ IPP

    private class Attr(val tag: Int, val name: String, val values: MutableList<ByteArray>)

    private class Req(val op: Int, val id: Int, val attrs: Map<String, Attr>, val data: ByteArray)

    private fun parse(b: ByteArray): Req {
        val d = DataInputStream(b.inputStream())
        d.readShort() // version
        val op = d.readUnsignedShort()
        val id = d.readInt()
        val attrs = LinkedHashMap<String, Attr>()
        var last: Attr? = null
        var read = 8
        while (true) {
            val tag = d.readUnsignedByte(); read++
            if (tag == 0x03) break
            if (tag < 0x10) continue
            val nl = d.readUnsignedShort(); read += 2
            val name = ByteArray(nl).also { d.readFully(it) }; read += nl
            val vl = d.readUnsignedShort(); read += 2
            val v = ByteArray(vl).also { d.readFully(it) }; read += vl
            val prev = last
            if (nl == 0 && prev != null) prev.values += v
            else {
                val at = Attr(tag, String(name, Charsets.UTF_8), mutableListOf(v))
                attrs[at.name] = at
                last = at
            }
        }
        return Req(op, id, attrs, b.copyOfRange(read, b.size))
    }

    private fun str(r: Req, name: String): String = r.attrs[name]?.values?.firstOrNull()?.let { String(it, Charsets.UTF_8) }.orEmpty()

    /** Écriture d'une réponse IPP. */
    private class W {
        val bytes = ByteArrayOutputStream()
        val d = DataOutputStream(bytes)
        fun group(tag: Int) = apply { d.writeByte(tag) }
        fun raw(tag: Int, name: String, vararg values: ByteArray) = apply {
            values.forEachIndexed { i, v ->
                d.writeByte(tag)
                val n = if (i == 0) name.toByteArray() else ByteArray(0)
                d.writeShort(n.size); d.write(n)
                d.writeShort(v.size); d.write(v)
            }
        }
        fun s(tag: Int, name: String, vararg v: String) = raw(tag, name, *v.map { it.toByteArray(Charsets.UTF_8) }.toTypedArray())
        fun i(tag: Int, name: String, vararg v: Int) = raw(tag, name, *v.map { int(it) }.toTypedArray())
        fun bool(name: String, v: Boolean) = raw(0x22, name, byteArrayOf(if (v) 1 else 0))
        fun range(name: String, lo: Int, hi: Int) = raw(0x33, name, int(lo) + int(hi))
        fun res(name: String, dpi: Int) = raw(0x32, name, int(dpi) + int(dpi) + byteArrayOf(3))
        /** Collection media-col (format A4, marges nulles). */
        fun mediaCol(name: String, x: Int, y: Int) = apply {
            begin(name)
            member("media-size"); begin("")
            member("x-dimension"); i(0x21, "", x)
            member("y-dimension"); i(0x21, "", y)
            end()
            for (m in listOf("media-bottom-margin", "media-left-margin", "media-right-margin", "media-top-margin")) { member(m); i(0x21, "", 0) }
            member("media-source"); s(0x44, "", "main")
            member("media-type"); s(0x44, "", "stationery")
            end()
        }
        private fun begin(name: String) = raw(0x34, name, ByteArray(0))
        private fun member(n: String) = raw(0x4A, "", n.toByteArray())
        private fun end() = raw(0x37, "", ByteArray(0))
        companion object {
            fun int(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
        }
    }

    private fun header(w: W, status: Int, id: Int) {
        w.d.writeShort(0x0200); w.d.writeShort(status); w.d.writeInt(id)
        w.group(0x01).s(0x47, "attributes-charset", "utf-8").s(0x48, "attributes-natural-language", "fr")
    }

    private fun ipp(c: Context, body: ByteArray, ip: String): ByteArray {
        val r = try { parse(body) } catch (_: Exception) {
            return W().also { header(it, 0x0400, 0); it.group(0x03) }.bytes.toByteArray()
        }
        val w = W()
        // Journal des échanges (diagnostic des téléphones) : opération, format, taille, attributs demandés.
        if (opLog++ < 400) ToqueApp.of(c).log.write("imprimante", "IPP ${"%04x".format(r.op)} de $ip" +
            str(r, "document-format").let { if (it.isNotEmpty()) " format=$it" else "" } +
            (if (r.data.isNotEmpty()) " données=${r.data.size}" else "") +
            (r.attrs["requested-attributes"]?.values?.joinToString(",", " demandés=") { String(it) }?.take(300) ?: ""))
        when (r.op) {
            0x000B -> { header(w, 0, r.id); printerAttrs(c, w) } // Get-Printer-Attributes
            0x0004 -> header(w, 0, r.id)                         // Validate-Job
            0x0002 -> { header(w, 0, r.id); job(c, w, received(c, r, ip)) } // Print-Job
            0x0005 -> { header(w, 0, r.id); job(c, w, jobIds.getAndIncrement(), state = 3) } // Create-Job
            0x0006 -> { header(w, 0, r.id); job(c, w, received(c, r, ip, r.attrs["job-id"]?.values?.firstOrNull()?.let { java.nio.ByteBuffer.wrap(it).int })) } // Send-Document
            0x0009 -> { header(w, 0, r.id); job(c, w, r.attrs["job-id"]?.values?.firstOrNull()?.let { java.nio.ByteBuffer.wrap(it).int } ?: 1) } // Get-Job-Attributes
            0x000A, 0x0008, 0x003C -> header(w, 0, r.id)        // Get-Jobs, Cancel-Job, Identify-Printer
            else -> header(w, 0x0501, r.id)
        }
        w.group(0x03)
        return w.bytes.toByteArray()
    }

    private fun job(c: Context, w: W, id: Int, state: Int = 9) {
        val ip = Received.localIp()
        w.group(0x02)
            .i(0x21, "job-id", id)
            .s(0x45, "job-uri", "ipp://$ip:$PORT$PATH/$id")
            .i(0x23, "job-state", state)
            .s(0x44, "job-state-reasons", if (state == 9) "job-completed-successfully" else "none")
            .s(0x42, "job-name", "recette")
    }

    /** Document reçu : enregistré puis confié à l'assistant (PDF ou photo). */
    private fun received(c: Context, r: Req, ip: String, jobId: Int? = null): Int {
        val id = jobId ?: jobIds.getAndIncrement()
        val data = r.data
        if (data.isEmpty()) return id
        val fmt = str(r, "document-format")
        val isPdf = fmt == "application/pdf" || (data.size > 4 && String(data, 0, 4, Charsets.US_ASCII) == "%PDF")
        val isJpeg = fmt == "image/jpeg" || (data.size > 3 && (data[0].toInt() and 0xFF) == 0xFF && (data[1].toInt() and 0xFF) == 0xD8)
        val isRaster = data.size > 4 && String(data, 0, 4, Charsets.US_ASCII) == "RaS2"
        val app = ToqueApp.of(c)
        if (isRaster) {
            // Téléphones Android : le service d'impression envoie des pages en image (PWG raster).
            val title = str(r, "job-name").ifEmpty { str(r, "document-name") }.ifEmpty { "recette" }
            val pages = try {
                PwgRaster.pages(data)
            } catch (e: Exception) {
                app.log.write("imprimante", "raster illisible : $e")
                return id
            }
            val stamp = System.currentTimeMillis() / 1000
            val files = pages.mapIndexed { i, b -> Received.target(c, "page-$stamp-${i + 1}.jpg").also { it.writeBytes(b) } }
            Received.trim(c, Prefs(c).receivedMaxMb)
            val user = str(r, "requesting-user-name").takeUnless { it.isBlank() || it.equals("mobile", true) || it.equals("anonymous", true) }
            val from = Inbox.sender(c, null, ip).ifEmpty { user.orEmpty() }
            app.log.write("imprimante", "« $title » reçu de ${from.ifEmpty { ip }} : ${files.size} page(s) (${Received.size(data.size.toLong())})")
            if (Inbox.available(c)) Inbox.receive(c, Inbox.Item(from, Inbox.Kind.PAGES, text = title, file = files.first(), mime = "image/jpeg", pages = files))
            return id
        }
        if (!isPdf && !isJpeg) {
            app.log.write("imprimante", "document ignoré ($fmt, ${data.size} octets) de $ip")
            return id
        }
        val title = str(r, "job-name").ifEmpty { str(r, "document-name") }
        val base = title.replace(Regex("[^\\p{L}\\p{N} _-]"), "").trim().take(40).ifEmpty { "recette-" + System.currentTimeMillis() / 1000 }
        val target = Received.target(c, base + if (isPdf) ".pdf" else ".jpg")
        target.writeBytes(data)
        Received.trim(c, Prefs(c).receivedMaxMb)
        val user = str(r, "requesting-user-name").takeUnless { it.isBlank() || it.equals("mobile", true) || it.equals("anonymous", true) }
        val from = Inbox.sender(c, null, ip).ifEmpty { user.orEmpty() }
        app.log.write("imprimante", "« $title » reçu de ${from.ifEmpty { ip }} (${Received.size(data.size.toLong())})")
        if (Inbox.available(c)) {
            Inbox.receive(c, Inbox.Item(from, if (isPdf) Inbox.Kind.PDF else Inbox.Kind.IMAGE, text = title, file = target,
                mime = if (isPdf) "application/pdf" else "image/jpeg"))
        }
        return id
    }

    private fun printerAttrs(c: Context, w: W) {
        val ip = Received.localIp()
        val up = ((System.currentTimeMillis() - started) / 1000).toInt() + 1
        w.group(0x04)
            .s(0x45, "printer-uri-supported", "ipp://$ip:$PORT$PATH")
            .s(0x44, "uri-security-supported", "none")
            .s(0x44, "uri-authentication-supported", "none")
            .s(0x42, "printer-name", name(c))
            .s(0x41, "printer-info", name(c))
            .s(0x41, "printer-location", "Cuisine")
            .s(0x41, "printer-make-and-model", "Robot cuisine Toque")
            .s(0x41, "printer-device-id", "MFG:Toque;MDL:Robot cuisine;CMD:PDF,JPEG;")
            .s(0x45, "printer-uuid", "urn:uuid:" + uuid(c))
            .s(0x45, "printer-more-info", "http://$ip:${ReceiverService.PORT}/")
            .i(0x23, "printer-state", 3)
            .s(0x44, "printer-state-reasons", "none")
            .s(0x41, "printer-state-message", "Prête")
            .s(0x42, "printer-dns-sd-name", name(c))
            .bool("printer-is-accepting-jobs", true)
            .i(0x21, "queued-job-count", 0)
            .i(0x21, "printer-up-time", up)
            .s(0x44, "ipp-versions-supported", "1.1", "2.0")
            .i(0x23, "operations-supported", 0x0002, 0x0004, 0x0005, 0x0006, 0x0008, 0x0009, 0x000A, 0x000B, 0x003C)
            .s(0x47, "charset-configured", "utf-8")
            .s(0x47, "charset-supported", "utf-8")
            .s(0x48, "natural-language-configured", "fr")
            .s(0x48, "generated-natural-language-supported", "fr", "en")
            .s(0x49, "document-format-default", "application/pdf")
            .s(0x49, "document-format-supported", "application/pdf", "image/pwg-raster", "image/jpeg")
            .res("pwg-raster-document-resolution-supported", 300)
            .s(0x44, "pwg-raster-document-type-supported", "srgb_8", "sgray_8")
            .s(0x44, "pwg-raster-document-sheet-back", "normal")
            .s(0x44, "pdl-override-supported", "attempted")
            .s(0x44, "compression-supported", "none")
            .bool("multiple-document-jobs-supported", false)
            .bool("color-supported", true)
            .i(0x21, "copies-default", 1).range("copies-supported", 1, 1)
            .s(0x44, "sides-default", "one-sided").s(0x44, "sides-supported", "one-sided")
            .s(0x44, "print-color-mode-default", "color").s(0x44, "print-color-mode-supported", "color", "monochrome")
            .i(0x23, "print-quality-default", 4).i(0x23, "print-quality-supported", 3, 4, 5)
            .i(0x23, "orientation-requested-default", 3).i(0x23, "orientation-requested-supported", 3, 4)
            .res("printer-resolution-default", 300).res("printer-resolution-supported", 300)
            .s(0x44, "media-default", "iso_a4_210x297mm")
            .s(0x44, "media-supported", "iso_a4_210x297mm", "na_letter_8.5x11in")
            .s(0x44, "media-ready", "iso_a4_210x297mm")
            .s(0x44, "media-source-supported", "main")
            .s(0x44, "media-type-supported", "stationery")
            .i(0x21, "media-bottom-margin-supported", 0).i(0x21, "media-left-margin-supported", 0)
            .i(0x21, "media-right-margin-supported", 0).i(0x21, "media-top-margin-supported", 0)
            .mediaCol("media-col-default", 21000, 29700)
            .mediaCol("media-col-ready", 21000, 29700)
            .s(0x44, "media-col-supported", "media-size", "media-bottom-margin", "media-left-margin", "media-right-margin", "media-top-margin", "media-source", "media-type")
            .s(0x44, "printer-kind", "document", "photo")
            .s(0x44, "urf-supported", "V1.4", "CP1", "W8", "SRGB24", "RS300", "DM1")
            .s(0x44, "job-creation-attributes-supported", "copies", "media", "media-col", "sides", "print-quality", "print-color-mode", "orientation-requested")
            .s(0x44, "which-jobs-supported", "completed", "not-completed")
    }
}
