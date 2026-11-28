package app.toque.media

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface

/**
 * Petit répondeur mDNS / DNS-SD pour UN service, avec ses sous-types (que NsdManager d'Android 6
 * et JmDNS ne publient pas correctement). Les iPhone ne listent une imprimante AirPrint que si elle
 * répond à « _universal._sub._ipp._tcp.local ».
 */
class Mdns(
    private val ip: String,
    private val host: String,            // ex. « robot-cuisine » → robot-cuisine.local
    private val instance: String,        // nom affiché, ex. « Robot cuisine – Léa »
    private val type: String,            // ex. « _ipp._tcp »
    private val subtypes: List<String>,  // ex. « _universal », « _print »
    private val port: Int,
    private val txt: Map<String, String>,
) {
    @Volatile private var socket: MulticastSocket? = null
    private val group = InetAddress.getByName("224.0.0.251")
    private val typeName = "$type.local"
    private val instanceName = "$instance.$typeName"
    private val hostName = "$host.local"

    fun start() {
        val s = MulticastSocket(null as java.net.SocketAddress?).apply {
            reuseAddress = true
            bind(InetSocketAddress(5353))
            timeToLive = 255
        }
        val nif = NetworkInterface.getByInetAddress(InetAddress.getByName(ip))
        if (nif != null) {
            s.networkInterface = nif
            s.joinGroup(InetSocketAddress(group, 5353), nif)
        } else s.joinGroup(group)
        socket = s
        Thread({ loop(s) }, "toque-mdns").apply { isDaemon = true }.start()
        // Annonces spontanées (RFC 6762 §8.3) : les téléphones déjà à l'écoute voient le robot tout de suite.
        Thread({
            for (delay in listOf(0L, 1000L, 3000L)) {
                Thread.sleep(delay)
                send(answer(subtypes + "", ttl = 4500), null)
            }
        }, "toque-mdns-annonce").apply { isDaemon = true }.start()
    }

    fun stop() {
        val s = socket ?: return
        socket = null
        try { send(answer(subtypes + "", ttl = 0), null) } catch (_: Exception) {}
        try { s.close() } catch (_: Exception) {}
    }

    private fun loop(s: MulticastSocket) {
        val buf = ByteArray(9000)
        while (!s.isClosed) {
            val p = DatagramPacket(buf, buf.size)
            try { s.receive(p) } catch (_: Exception) { if (s.isClosed) break else continue }
            try { handle(p) } catch (_: Exception) {}
        }
    }

    private fun handle(p: DatagramPacket) {
        val d = p.data
        val len = p.length
        if (len < 12) return
        val flags = u16(d, 2)
        if (flags and 0x8000 != 0) return // réponse d'un autre appareil
        val qd = u16(d, 4)
        var off = 12
        val wanted = LinkedHashSet<String>() // sous-types à annoncer ("" = type principal)
        var wantSrv = false
        var wantA = false
        var unicast = p.port != 5353
        repeat(qd) {
            val (name, next) = readName(d, off, len)
            if (next + 4 > len) return
            val qtype = u16(d, next)
            if (u16(d, next + 2) and 0x8000 != 0) unicast = true
            off = next + 4
            val n = name.lowercase().trimEnd('.')
            when {
                n == typeName.lowercase() && (qtype == 12 || qtype == 255) -> wanted += ""
                subtypes.any { n == "$it._sub.$typeName".lowercase() } && (qtype == 12 || qtype == 255) ->
                    wanted += subtypes.first { n == "$it._sub.$typeName".lowercase() }
                n == "_services._dns-sd._udp.local" && qtype == 12 -> wanted += "services"
                n == instanceName.lowercase() -> wantSrv = true
                n == hostName.lowercase() && (qtype == 1 || qtype == 255) -> wantA = true
            }
        }
        if (wanted.isEmpty() && !wantSrv && !wantA) return
        val msg = when {
            "services" in wanted -> packet(listOf(rr(name("_services._dns-sd._udp.local"), 12, 4500, name(typeName))), emptyList())
            wanted.isNotEmpty() -> answer(wanted.toList(), 4500)
            wantSrv -> packet(listOf(srv(4500), txt(4500)), listOf(a(120)))
            else -> packet(listOf(a(120)), emptyList())
        }
        send(msg, if (unicast && p.port != 5353) InetSocketAddress(p.address, p.port) else null, id = if (p.port != 5353) u16(d, 0) else 0)
    }

    /** PTR (type et sous-types demandés) + SRV, TXT et A en complément. */
    private fun answer(which: List<String>, ttl: Int): ByteArray {
        val ptrs = which.filter { it != "services" }.map { st ->
            rr(name(if (st.isEmpty()) typeName else "$st._sub.$typeName"), 12, ttl, name(instanceName))
        }
        return packet(ptrs, listOf(srv(ttl), txt(ttl), a(if (ttl == 0) 0 else 120)))
    }

    private fun srv(ttl: Int): ByteArray {
        val b = ByteArrayOutputStream(); val o = DataOutputStream(b)
        o.writeShort(0); o.writeShort(0); o.writeShort(port); o.write(name(hostName))
        return rr(name(instanceName), 33, ttl, b.toByteArray(), flush = true)
    }

    private fun txt(ttl: Int): ByteArray {
        val b = ByteArrayOutputStream()
        for ((k, v) in txt) {
            val e = "$k=$v".toByteArray(Charsets.UTF_8).take(255).toByteArray()
            b.write(e.size); b.write(e)
        }
        return rr(name(instanceName), 16, ttl, b.toByteArray(), flush = true)
    }

    private fun a(ttl: Int) = rr(name(hostName), 1, ttl, InetAddress.getByName(ip).address, flush = true)

    private fun rr(n: ByteArray, type: Int, ttl: Int, data: ByteArray, flush: Boolean = false): ByteArray {
        val b = ByteArrayOutputStream(); val o = DataOutputStream(b)
        o.write(n); o.writeShort(type); o.writeShort(if (flush) 0x8001 else 1); o.writeInt(ttl)
        o.writeShort(data.size); o.write(data)
        return b.toByteArray()
    }

    private fun packet(answers: List<ByteArray>, extra: List<ByteArray>, id: Int = 0): ByteArray {
        val b = ByteArrayOutputStream(); val o = DataOutputStream(b)
        o.writeShort(id); o.writeShort(0x8400); o.writeShort(0); o.writeShort(answers.size); o.writeShort(0); o.writeShort(extra.size)
        answers.forEach { o.write(it) }; extra.forEach { o.write(it) }
        return b.toByteArray()
    }

    private fun send(msg: ByteArray, to: InetSocketAddress?, id: Int = 0) {
        val s = socket ?: return
        val m = if (id != 0) msg.copyOf().also { it[0] = (id shr 8).toByte(); it[1] = id.toByte() } else msg
        s.send(DatagramPacket(m, m.size, to ?: InetSocketAddress(group, 5353)))
    }

    /** Nom DNS : l'étiquette d'instance peut contenir espaces et accents (UTF-8). */
    private fun name(n: String): ByteArray {
        val b = ByteArrayOutputStream()
        val labels = if (n.startsWith("$instance.")) listOf(instance) + n.removePrefix("$instance.").split('.') else n.split('.')
        for (l in labels.filter { it.isNotEmpty() }) {
            val e = l.toByteArray(Charsets.UTF_8).take(63).toByteArray()
            b.write(e.size); b.write(e)
        }
        b.write(0)
        return b.toByteArray()
    }

    private fun u16(d: ByteArray, i: Int) = ((d[i].toInt() and 0xFF) shl 8) or (d[i + 1].toInt() and 0xFF)

    /** Lit un nom (avec pointeurs de compression) ; rend le nom et la position après lui. */
    private fun readName(d: ByteArray, start: Int, len: Int): Pair<String, Int> {
        val sb = StringBuilder()
        var i = start
        var end = -1
        var jumps = 0
        while (i < len) {
            val l = d[i].toInt() and 0xFF
            if (l == 0) { i++; break }
            if (l and 0xC0 == 0xC0) {
                if (end < 0) end = i + 2
                i = ((l and 0x3F) shl 8) or (d[i + 1].toInt() and 0xFF)
                if (++jumps > 20) break
                continue
            }
            if (i + 1 + l > len) break
            sb.append(String(d, i + 1, l, Charsets.UTF_8)).append('.')
            i += l + 1
        }
        return sb.toString() to (if (end >= 0) end else i)
    }
}
