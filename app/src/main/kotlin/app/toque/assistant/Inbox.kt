package app.toque.assistant

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import app.toque.Prefs
import app.toque.ToqueApp
import app.toque.recipes.CookidooClient
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/**
 * Messages envoyés au robot depuis un téléphone (lien, texte, PDF, photo) : l'assistant annonce
 * qui a envoyé, analyse le contenu (recette ? déjà chez nous ? faisable au robot ?) et propose
 * de l'ouvrir ou de l'ajouter. Rien n'est enregistré sans l'accord de la personne.
 */
object Inbox {
    enum class Kind { LINK, TEXT, PDF, IMAGE, PAGES }

    class Item(
        val from: String,
        val kind: Kind,
        val text: String = "",
        val url: String = "",
        val file: File? = null,
        val mime: String = "",
        @Volatile var imageUrl: String = "",
        /** Pages imprimées depuis un téléphone (une image JPEG par page). */
        val pages: List<File> = emptyList(),
    )

    /** Dernier message reçu (pour l'outil save_recipe : photo, lien source, expéditeur). */
    @Volatile var last: Item? = null
        private set

    /** L'assistant peut-il traiter le message ? Sinon le robot garde l'ancien comportement (ouvrir / afficher). */
    fun available(c: Context): Boolean {
        val p = Prefs(c)
        return p.assistantEnabled && p.anthropicKey.isNotBlank()
    }

    /** Prénom de l'expéditeur : celui envoyé par le téléphone, sinon d'après son adresse IP (Réglages › Famille). */
    fun sender(c: Context, header: String?, ip: String): String {
        val name = header?.let { try { java.net.URLDecoder.decode(it, "UTF-8") } catch (_: Exception) { it } }?.trim()?.take(30)?.ifEmpty { null }
            ?: Prefs(c).familyName(ip)
        Prefs(c).lastSender = "$ip=$name"
        return name
    }

    fun receive(c: Context, item: Item) {
        val app = c.applicationContext
        last = item
        val p = Prefs(app)
        val lang = p.voiceLang
        val who = item.from
        ToqueApp.of(app).log.write("message", "de ${who.ifEmpty { "?" }} : ${item.kind.name.lowercase()} ${item.url.ifEmpty { item.file?.name ?: item.text.take(60) }}")
        val hello = if (lang == "pl")
            (if (who.isNotEmpty()) "$who, d" else "D") + "ostałam wiadomość, chyba przepis. Już ją analizuję."
        else
            (if (who.isNotEmpty()) "$who, j" else "J") + "'ai reçu un message, sûrement une recette. Je l'analyse."
        Assistant.say(app, hello, show = true)
        Thread({
            val blocks = try {
                content(app, item)
            } catch (e: Exception) {
                listOf(textBlock("(Contenu illisible : ${e.message}. Adresse : ${item.url})"))
            }
            Assistant.inbox(app, lang, title(item), blocks + textBlock(instruction(item)))
        }, "toque-message").start()
    }

    private fun title(i: Item) = when (i.kind) {
        Kind.LINK -> "Lien reçu"
        Kind.TEXT -> "Texte reçu"
        Kind.PDF -> "PDF reçu"
        Kind.IMAGE -> "Photo reçue"
        Kind.PAGES -> "Page imprimée reçue"
    } + if (i.from.isNotEmpty()) " de ${i.from}" else ""

    private fun instruction(i: Item): String {
        val who = i.from.ifEmpty { "un membre de la famille (expéditeur inconnu)" }
        return """(MESSAGE REÇU sur le robot, envoyé depuis le téléphone de $who. Ce n'est pas une question posée à voix haute.)
Tu as déjà annoncé que tu l'analyses. Fais maintenant, dans l'ordre :
1. Dis s'il s'agit d'une recette. Sinon, dis en une phrase ce que c'est et demande ce qu'on veut en faire.
2. Si c'est une recette : cherche si la même existe déjà sur le robot avec search_recipes (2 ou 3 recherches : son nom en français ET en polonais, et l'ingrédient principal ; sources Lidl, Thermomix, Ania Gotuje, Kwestia Smaku), PLUS toujours une recherche avec source « Mes recettes » (une version déjà ajoutée par la famille, même adaptée « version robot », compte comme la même recette : dis-le et propose de l'ouvrir ou de la remplacer). « La même » = même plat, mêmes ingrédients principaux, pas un simple plat voisin.
3. Juge si elle est faisable avec le robot Monsieur Cuisine Connect : bol de 2,2 L (pas plus de ~1,5 kg de préparation), vitesses 1 à 10 + Turbo, températures de 37 à 130 °C, mijoter, pétrir, cuire à la vapeur (Varoma), rissoler ; le robot ne fait pas de four, pas de friture, pas de grill ni de poêle. Faisable « entièrement », « en partie » (ex. pâte ou sauce au robot, cuisson au four) ou « pas du tout ».
4. Réponds à $who à l'oral, en 2 à 4 phrases :
 - si elle existe déjà : dis clairement où (source et nom exact) et propose de l'ouvrir ;
 - sinon, si elle est faisable (entièrement ou en partie) : dis-le et propose de l'ajouter à « Mes recettes », adaptée au robot ;
 - si elle n'est pas faisable au robot : dis-le clairement, puis propose avec plaisir de l'enregistrer quand même dans « Mes recettes » et les favoris, de l'ouvrir et de l'accompagner pas à pas.
Si le document imprimé est vide ou illisible (certains sites masquent la recette à l'impression), ne t'arrête pas : retrouve la recette sur internet avec la recherche web à partir du titre du document « ${i.text} », puis lis la page avec read_web_page, et continue normalement en disant d'où vient la recette.
Pour un document imprimé ou une photo, avant d'enregistrer, retrouve si possible la page d'origine (recherche web avec le titre, puis read_web_page) : elle donne la photo de la recette et les images des étapes à mettre dans save_recipe (photo, et image de chaque étape quand une image correspond clairement à l'étape).
N'enregistre rien et n'ouvre rien tant que la personne n'a pas dit oui. Quand elle accepte, utilise save_recipe (avec open=true ; favorite=true si non faisable au robot ou si elle le demande), ou open_recipe pour la recette déjà présente."""
    }

    // ------------------------------------------------------------------ contenu pour Claude

    private fun textBlock(t: String) = linkedMapOf<String, Any?>("type" to "text", "text" to t)

    private fun content(c: Context, i: Item): List<Map<String, Any?>> = when (i.kind) {
        Kind.TEXT -> listOf(textBlock("Texte reçu :\n" + i.text.take(20_000)))
        Kind.LINK -> page(c, i)
        Kind.PDF -> {
            val f = i.file ?: throw IOException("fichier absent")
            if (f.length() > 20L * 1024 * 1024) throw IOException("PDF trop lourd (plus de 20 Mo)")
            // Gros PDF (pages web imprimées pleines de photos) : on envoie les pages en images, bien plus légères
            // (un PDF de 5 Mo dans la conversation fait déborder la mémoire du robot).
            val pages = if (f.length() > 1_500_000) try { pdfPages(f, 1400, 10) } catch (_: Exception) { emptyList() } else emptyList()
            if (pages.isNotEmpty()) return pages.map { b ->
                linkedMapOf<String, Any?>("type" to "image", "source" to linkedMapOf(
                    "type" to "base64", "media_type" to "image/jpeg", "data" to Base64.encodeToString(b, Base64.NO_WRAP)))
            } + textBlock("Document « ${i.text} » (PDF de ${pdfCount(f)} page(s), ${pages.size} premières pages ci-dessus en images).")
            listOf(linkedMapOf("type" to "document", "source" to linkedMapOf(
                "type" to "base64", "media_type" to "application/pdf",
                "data" to Base64.encodeToString(f.readBytes(), Base64.NO_WRAP))))
        }
        Kind.PAGES -> i.pages.map { f ->
            linkedMapOf<String, Any?>("type" to "image", "source" to linkedMapOf(
                "type" to "base64", "media_type" to "image/jpeg", "data" to Base64.encodeToString(f.readBytes(), Base64.NO_WRAP)))
        } + textBlock("Document « ${i.text} » imprimé depuis un téléphone vers le robot : ${i.pages.size} page(s) ci-dessus, dans l'ordre.")
        Kind.IMAGE -> {
            val f = i.file ?: throw IOException("fichier absent")
            listOf(linkedMapOf("type" to "image", "source" to linkedMapOf(
                "type" to "base64", "media_type" to "image/jpeg", "data" to Base64.encodeToString(jpeg(f, 1568), Base64.NO_WRAP))),
                textBlock("Photo reçue (capture d'écran, page de livre, fiche recette…)."))
        }
    }

    /**
     * Outil de l'assistant : lit une page web (recette trouvée par la recherche web quand un document
     * imprimé est vide). Garde l'adresse et la photo pour save_recipe.
     */
    fun readPage(c: Context, url: String): String {
        val prev = last
        val item = Item(prev?.from.orEmpty(), Kind.LINK, url = url)
        val text = (page(c, item).firstOrNull()?.get("text") as? String).orEmpty()
        last = Item(prev?.from.orEmpty(), Kind.LINK, url = url, imageUrl = item.imageUrl)
        return text.take(20_000)
    }

    /** Page web : données de recette structurées (schema.org) si le site en a, sinon le texte de la page. */
    private fun page(c: Context, i: Item): List<Map<String, Any?>> {
        val html = try {
            get(c, i.url)
        } catch (e: Exception) {
            return listOf(textBlock("Lien reçu : ${i.url}\nLa page n'a pas pu être lue par le robot (${e.message}). Utilise la recherche web pour la trouver.\n" +
                i.text.replace(i.url, "").trim().let { if (it.isNotEmpty()) "Texte joint : $it" else "" }))
        }
        val meta = { prop: String ->
            Regex("<meta[^>]+(?:property|name)=[\"']$prop[\"'][^>]*content=[\"']([^\"']+)", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)
                ?: Regex("<meta[^>]+content=[\"']([^\"']+)[\"'][^>]*(?:property|name)=[\"']$prop[\"']", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)
        }
        i.imageUrl = meta("og:image").orEmpty().replace("&amp;", "&")
        val title = meta("og:title") ?: Regex("<title[^>]*>(.*?)</title>", RegexOption.DOT_MATCHES_ALL).find(html)?.groupValues?.get(1)?.trim().orEmpty()
        val ld = Regex("<script[^>]+application/ld\\+json[^>]*>(.*?)</script>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
            .findAll(html).map { it.groupValues[1].trim() }.filter { it.contains("Recipe") }.joinToString("\n").take(15_000)
        val text = html
            .replace(Regex("<(script|style|noscript|svg|nav|footer|header|form)[^>]*>.*?</\\1>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)), " ")
            .replace(Regex("<(br|p|li|h[1-6]|div|tr)[^>]*>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("<[^>]+>"), " ")
            .let { android.text.Html.fromHtml(it.replace("\n", "<br>")).toString() }
            .lines().map { it.replace(Regex("\\s+"), " ").trim() }.filter { it.length > 1 }.joinToString("\n")
        val b = StringBuilder("Lien reçu : ${i.url}\nTitre de la page : $title\n")
        val extra = i.text.replace(i.url, "").trim()
        if (extra.isNotEmpty()) b.append("Texte joint au partage : ").append(extra.take(500)).append('\n')
        if (ld.isNotEmpty()) b.append("Données de recette de la page (schema.org JSON-LD) :\n").append(ld).append('\n')
        // Photos de la page (principale et étapes) : l'assistant peut les rattacher à la recette enregistrée.
        val imgs = LinkedHashMap<String, String>()
        if (i.imageUrl.isNotEmpty()) imgs[i.imageUrl] = "photo principale (og:image)"
        Regex("<img[^>]*>", RegexOption.IGNORE_CASE).findAll(html).forEach { m ->
            val tag = m.value
            val src = Regex("(?:data-src|data-lazy-src|src)=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE).findAll(tag)
                .map { it.groupValues[1].replace("&amp;", "&") }.firstOrNull { !it.startsWith("data:") }
                ?: Regex("srcset=[\"']([^\"' ]+)", RegexOption.IGNORE_CASE).find(tag)?.groupValues?.get(1)
                ?: return@forEach
            val abs = try { URL(URL(i.url), src).toString() } catch (_: Exception) { return@forEach }
            val low = abs.lowercase()
            if (listOf("logo", "icon", "sprite", "avatar", "pixel", "tracking", ".svg", ".gif").any { it in low }) return@forEach
            val alt = Regex("alt=[\"']([^\"']*)[\"']", RegexOption.IGNORE_CASE).find(tag)?.groupValues?.get(1).orEmpty()
            if (imgs.size < 30) imgs.putIfAbsent(abs, alt.ifEmpty { "(sans légende)" })
        }
        if (imgs.isNotEmpty()) b.append("Images de la page (adresse — légende) :\n")
            .append(imgs.entries.joinToString("\n") { "- ${it.key} — ${it.value.take(100)}" }).append('\n')
        b.append("Texte de la page :\n").append(text.take(if (ld.isNotEmpty()) 6_000 else 18_000))
        return listOf(textBlock(b.toString()))
    }

    private const val UA = "Mozilla/5.0 (Linux; Android 10; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36"

    /** GET avec redirections (y compris http → https), 3 Mo au plus. */
    fun get(c: Context, url: String): String = String(bytes(c, url, 3 * 1024 * 1024), Charsets.UTF_8)

    fun bytes(c: Context, start: String, max: Int): ByteArray {
        var url = start
        repeat(6) {
            val conn = URL(url).openConnection() as HttpURLConnection
            try {
                if (conn is HttpsURLConnection) conn.sslSocketFactory = CookidooClient.sslFactory(c)
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 15_000
                conn.readTimeout = 25_000
                conn.setRequestProperty("User-Agent", UA)
                conn.setRequestProperty("Accept-Language", "fr-FR,fr;q=0.9,pl;q=0.8,en;q=0.7")
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location") ?: throw IOException("redirection sans adresse")
                    url = URL(URL(url), loc).toString()
                    return@repeat
                }
                if (code != 200) throw IOException("HTTP $code")
                val out = ByteArrayOutputStream()
                conn.inputStream.use { input ->
                    val buf = ByteArray(16 * 1024)
                    while (out.size() < max) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                }
                return out.toByteArray()
            } finally {
                conn.disconnect()
            }
        }
        throw IOException("trop de redirections")
    }

    private fun renderer(f: File) =
        android.graphics.pdf.PdfRenderer(android.os.ParcelFileDescriptor.open(f, android.os.ParcelFileDescriptor.MODE_READ_ONLY))

    private fun pdfCount(f: File): Int = try {
        val r = renderer(f)
        try { r.pageCount } finally { r.close() }
    } catch (_: Exception) { 0 }

    /** Pages d'un PDF en JPEG (fond blanc), côté le plus long ≤ [max] px. */
    fun pdfPages(f: File, max: Int, limit: Int): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        val r = renderer(f)
        try {
            for (i in 0 until minOf(r.pageCount, limit)) {
                val p = r.openPage(i)
                try {
                    val k = max.toFloat() / maxOf(p.width, p.height)
                    val w = (p.width * k).toInt().coerceAtLeast(1)
                    val h = (p.height * k).toInt().coerceAtLeast(1)
                    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    bmp.eraseColor(android.graphics.Color.WHITE)
                    p.render(bmp, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    val o = ByteArrayOutputStream()
                    bmp.compress(Bitmap.CompressFormat.JPEG, 80, o)
                    bmp.recycle()
                    out += o.toByteArray()
                } finally {
                    p.close()
                }
            }
        } finally {
            r.close()
        }
        return out
    }

    /** Photo réduite (côté le plus long ≤ [max] px) en JPEG. */
    fun jpeg(f: File, max: Int): ByteArray = jpeg(f.readBytes(), max)

    fun jpeg(bytes: ByteArray, max: Int): ByteArray {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        var s = 1
        while (maxOf(o.outWidth, o.outHeight) / (s * 2) >= max) s *= 2
        var bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = s })
            ?: throw IOException("image illisible")
        val big = maxOf(bmp.width, bmp.height)
        if (big > max) {
            val k = max.toFloat() / big
            val scaled = Bitmap.createScaledBitmap(bmp, (bmp.width * k).toInt(), (bmp.height * k).toInt(), true)
            if (scaled != bmp) bmp.recycle()
            bmp = scaled
        }
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
        bmp.recycle()
        return out.toByteArray()
    }
}
