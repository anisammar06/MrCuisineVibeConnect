package app.toque.assistant

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import app.toque.ToqueApp
import app.toque.core.json.Json
import app.toque.core.json.list
import app.toque.core.json.obj
import app.toque.core.json.str
import app.toque.core.recipes.RecipeCodec
import app.toque.core.recipes.RecipeSource
import app.toque.core.i18n.tr
import app.toque.core.recipes.RecipeFilter
import app.toque.core.recipes.SearchIndex
import app.toque.kitchen.Cooked
import app.toque.kitchen.Shopping
import app.toque.kitchen.Timers
import app.toque.media.MediaRemote
import app.toque.recipes.RecipeRepo
import app.toque.ui.MainActivity
import app.toque.ui.Screen
import app.toque.ui.screens.CookScreen
import app.toque.ui.screens.CookidooSearchScreen
import app.toque.ui.screens.ManualScreen
import app.toque.ui.screens.MediaScreen
import app.toque.ui.screens.ProgramsScreen
import app.toque.ui.screens.RecipeScreen
import app.toque.ui.screens.RecipesScreen
import app.toque.ui.screens.ScaleScreen
import app.toque.ui.screens.SettingsScreen
import app.toque.ui.screens.ShoppingScreen
import app.toque.ui.screens.SpotifyScreen
import app.toque.ui.screens.SpotifyLibraryScreen
import app.toque.media.SpotifyApi
import app.toque.media.SpotifyService
import app.toque.ui.screens.TimersScreen
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Outils que Claude peut appeler. Aucun ne démarre le moteur. */
internal class Tools(private val c: Context) {
    private val app = ToqueApp.of(c)
    private val repos: List<Pair<String, RecipeRepo>> = listOf(
        "Lidl FR" to app.recipesFr, "Lidl PL" to app.recipesPl, "Thermomix FR" to app.tmFr, "Thermomix PL" to app.tmPl,
        "Ania Gotuje" to app.webAnia, "Kwestia Smaku" to app.webKwestia, "Mes recettes" to app.perso,
    )

    fun run(name: String, input: Map<String, Any?>): String = Json.write(when (name) {
        "search_recipes" -> search(input)
        "recipes_with_ingredients" -> withIngredients(input)
        "get_recipe" -> recipe(input.str("id").orEmpty())
        "cooking_history" -> history((input["limit"] as? Number)?.toInt() ?: 20)
        "open_recipe" -> open(input.str("id").orEmpty())
        "save_recipe" -> saveRecipe(input)
        "read_web_page" -> {
            val url = input.str("url").orEmpty()
            if (!url.startsWith("http")) mapOf("error" to "adresse invalide")
            else try { mapOf("url" to url, "content" to Inbox.readPage(c, url)) } catch (e: Exception) { mapOf("error" to "page illisible : ${e.message}") }
        }
        "open_screen" -> openScreen(input)
        "open_app" -> openApp(input.str("name").orEmpty())
        "list_apps" -> mapOf("apps" to launchable().map { it.first })
        "cook_step" -> cookStep(input.str("action").orEmpty())
        "spotify" -> spotify(input)
        "start_timer" -> startTimer(input)
        "stop_timer" -> stopTimer(input.str("name").orEmpty())
        "shopping_list" -> shopping(input)
        "media" -> media(input.str("action").orEmpty())
        "machine" -> machine(input.str("action").orEmpty())
        else -> mapOf("error" to "outil inconnu : $name")
    })

    private fun entry(source: String, e: SearchIndex.Entry) = linkedMapOf<String, Any?>(
        "id" to e.id, "title" to e.title, "source" to source,
        "minutes" to e.totalMinutes.takeIf { it > 0 }, "favorite" to e.favorite,
        "rating" to e.rating.takeIf { it > 0 }, "category" to e.category.ifEmpty { null },
    )

    private fun search(input: Map<String, Any?>): Any {
        val q = input.str("query").orEmpty()
        val limit = ((input["limit"] as? Number)?.toInt() ?: 8).coerceIn(1, 20)
        val filter = RecipeFilter(
            favoritesOnly = input["favorites_only"] == true,
            maxMinutes = (input["max_minutes"] as? Number)?.toInt() ?: 0,
        )
        val wanted = input.str("source").orEmpty().lowercase()
        val hits = repos.filter { wanted.isEmpty() || it.first.lowercase().contains(wanted) }
            .flatMap { (label, repo) -> repo.index.search(q, filter, limit).map { Triple(label, it.entry, it.score) } }
        val sorted = if (q.isBlank()) hits.shuffled() else hits.sortedByDescending { it.third }
        return mapOf("results" to sorted.take(limit).map { entry(it.first, it.second) }, "total_found" to hits.size)
    }

    private fun withIngredients(input: Map<String, Any?>): Any {
        val list = input["ingredients"].list().mapNotNull { it?.toString() }
        val hits = repos.flatMap { (label, repo) -> repo.index.withIngredients(list).take(10).map { Triple(label, it.entry, it.matched) } }
        return mapOf("results" to hits.sortedByDescending { it.third }.take(10).map { entry(it.first, it.second) + ("ingredients_matched" to it.third) })
    }

    private fun find(id: String): Pair<String, RecipeRepo>? = repos.firstOrNull { it.second.get(id) != null }

    private fun recipe(id: String): Any {
        val (label, repo) = find(id) ?: return mapOf("error" to "recette introuvable")
        val r = repo.get(id) ?: return mapOf("error" to "recette introuvable")
        return linkedMapOf(
            "id" to r.id, "title" to r.title, "source" to label, "servings" to r.servings,
            "total_minutes" to r.totalMinutes, "prep_minutes" to r.prepMinutes, "difficulty" to r.difficulty,
            "ingredients" to r.allIngredients.map { it.display },
            "steps" to r.steps.mapIndexed { i, s -> "${i + 1}. ${s.text.take(if (r.id.startsWith("ania-") || r.id.startsWith("kw-")) 700 else 240)}" + (s.machine?.let { " [${it.summary}]" } ?: "") }.take(30),
            "notes" to r.notes.take(400),
        )
    }

    private fun history(limit: Int): Any {
        val fmt = SimpleDateFormat("EEEE d MMMM", Locale.FRANCE)
        val all = Cooked.all(c)
        return mapOf(
            "cooked" to all.takeLast(limit.coerceIn(1, 100)).reversed().map { linkedMapOf("title" to it.title, "id" to it.id, "date" to fmt.format(Date(it.at))) },
            "count" to all.size,
            "note" to if (all.isEmpty()) "historique vide : il se remplit quand une recette est cuisinée sur le robot" else null,
        )
    }

    /** Exécute [block] sur le fil de l'interface, en ramenant Toque au premier plan si besoin. */
    private fun onUi(block: (MainActivity) -> Any): Any {
        val a = MainActivity.instance ?: return mapOf("error" to "écran de Toque indisponible")
        var out: Any = mapOf("ok" to true)
        val done = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
            try {
                if (!a.resumed) c.startActivity(Intent(c, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
                out = block(a)
            } catch (e: Exception) {
                out = mapOf("error" to (e.message ?: e.toString()))
            } finally {
                done.countDown()
            }
        }
        done.await(4, TimeUnit.SECONDS)
        return out
    }

    /**
     * Enregistre une recette reçue dans « Mes recettes ». Les réglages robot proposés sont vérifiés
     * avec les règles de sécurité de la machine : un réglage refusé est retiré et l'étape marquée « à vérifier ».
     */
    /** Le modèle envoie parfois un objet ou une liste sous forme de texte JSON : on le relit. */
    private fun unwrap(v: Any?): Any? = if (v is String && v.trim().let { it.startsWith("{") || it.startsWith("[") })
        try { Json.parse(v.trim()) } catch (_: Exception) { v } else v

    private fun saveRecipe(input: Map<String, Any?>): Any {
        // La recette est normalement dans « recipe » ; parfois ses champs arrivent à la racine.
        val nested = unwrap(input["recipe"]).obj()
        val m = LinkedHashMap(if (nested.isNotEmpty()) nested else input.filterKeys { it !in setOf("favorite", "open", "replace") })
        for (k in m.keys.toList()) m[k] = unwrap(m[k])
        if (!m.containsKey("steps")) (m["instructions"] ?: m["etapes"])?.let { m["steps"] = it }
        // Étapes en simple texte, ingrédients en liste à plat : on les met au format attendu.
        m["steps"] = m["steps"].list().map { if (it is String) mapOf("text" to it) else it }
        val ing = m["ingredients"].list()
        if (ing.isNotEmpty() && ing.none { (it as? Map<*, *>)?.containsKey("items") == true })
            m["ingredients"] = listOf(mapOf("group" to "", "items" to ing.map { if (it is String) it else it }))
        app.log.write("message", "save_recipe reçu : ${Json.write(input).length} car., clés ${input.keys}/${m.keys.take(12)}, " +
            "${m["ingredients"].list().size} groupes, ${m["steps"].list().size} étapes")
        val title = m.str("title")?.trim().orEmpty()
        if (title.isEmpty()) return mapOf("error" to "recette sans titre")
        val repo = app.perso
        var id = "perso-" + RecipeCodec.slug(title)
        var n = 2
        while (repo.get(id) != null && input["replace"] != true) id = "perso-" + RecipeCodec.slug(title) + "-" + n++
        m["id"] = id
        m["source"] = "user"
        val item = Inbox.last
        if (m.str("author").isNullOrBlank() && item?.from?.isNotEmpty() == true) m["author"] = tr("Envoyée par %s", item.from)
        if (item?.url?.isNotEmpty() == true) m["notes"] = listOfNotNull(m.str("notes")?.takeIf { it.isNotBlank() }, tr("Source : %s", item.url)).joinToString("\n")
        val parsed = RecipeCodec.fromMap(m, RecipeSource.USER) ?: return mapOf("error" to "recette illisible")
        // Recette incomplète (ingrédients ou étapes manquants) : on n'enregistre pas, l'assistant doit la renvoyer en entier.
        if (parsed.allIngredients.isEmpty() || parsed.steps.size < 2)
            return mapOf("error" to "recette incomplète (${parsed.allIngredients.size} ingrédients, ${parsed.steps.size} étapes) : renvoie save_recipe avec TOUS les ingrédients (groupes avec items) et TOUTES les étapes, dans des tableaux JSON (pas du texte)")
        var refused = 0
        val steps = parsed.steps.map { st ->
            val mc = st.machine
            val s2 = if (mc != null && !mc.valid) { refused++; st.copy(machine = null, needsReview = true) } else st
            // Images d'étapes : adresses web seulement (affichées et gardées en cache au premier affichage).
            if (s2.image.isNotEmpty() && !s2.image.startsWith("http")) s2.copy(image = "") else s2
        }
        // Photo : celle de la page web, ou la photo envoyée.
        var image = ""
        val photoUrl = m.str("photo")?.takeIf { it.startsWith("http") }
        try {
            val photo = item?.file
            val bytes = when {
                photoUrl != null -> Inbox.bytes(c, photoUrl, 8 * 1024 * 1024)
                item == null -> null
                item.imageUrl.isNotEmpty() -> Inbox.bytes(c, item.imageUrl, 8 * 1024 * 1024)
                item.kind == Inbox.Kind.IMAGE && photo != null -> photo.readBytes()
                item.kind == Inbox.Kind.PAGES && item.pages.isNotEmpty() -> item.pages[0].readBytes()
                else -> null
            }
            if (bytes != null) {
                java.io.File(repo.imagesDir, "$id.jpg").writeBytes(Inbox.jpeg(bytes, 720))
                image = "$id.jpg"
            }
        } catch (_: Exception) {
        }
        val favorite = input["favorite"] == true
        val r = parsed.copy(id = id, steps = steps, image = image.ifEmpty { parsed.image }, favorite = favorite)
        repo.upsertAll(listOf(r))
        if (favorite) repo.setFavorite(id, true)
        app.log.write("message", "recette ajoutée : ${r.title} (${r.machineSteps} étapes robot)")
        val out = linkedMapOf<String, Any?>("ok" to true, "id" to id, "title" to r.title, "robot_steps" to r.machineSteps,
            "refused_settings" to refused, "favorite" to favorite)
        if (input["open"] != false) onUi { a -> a.push(RecipeScreen(a, r, repo)); true }
        return out
    }

    private fun open(id: String): Any {
        val (_, repo) = find(id) ?: return mapOf("error" to "recette introuvable")
        val r = repo.get(id) ?: return mapOf("error" to "recette introuvable")
        return onUi { a -> a.push(RecipeScreen(a, r, repo)); mapOf("ok" to true, "opened" to r.title) }
    }

    private fun openScreen(input: Map<String, Any?>): Any {
        val name = input.str("screen").orEmpty()
        return onUi { a ->
            val s: Screen? = when (name) {
                "home" -> { a.home(); null }
                "back" -> { a.back(); null }
                "recipes" -> RecipesScreen(a)
                "favorites" -> RecipesScreen(a, favorites = true)
                "thermomix_recipes" -> RecipesScreen(a, thermomix = true)
                "polish_recipes" -> RecipesScreen(a, web = true)
                "cookidoo_search" -> CookidooSearchScreen(a, input.str("query").orEmpty())
                "shopping_list" -> ShoppingScreen(a)
                "timers" -> TimersScreen(a)
                "manual_cooking" -> ManualScreen(a)
                "programs" -> ProgramsScreen(a)
                "scale" -> ScaleScreen(a)
                "media" -> MediaScreen(a)
                "spotify" -> SpotifyScreen(a)
                "spotify_library" -> SpotifyLibraryScreen(a)
                "settings" -> SettingsScreen(a)
                "guided_cooking" -> {
                    val cur = a.current
                    if (cur is RecipeScreen) CookScreen(a, cur.recipe, 0)
                    else return@onUi mapOf("error" to "ouvrez d'abord une recette")
                }
                else -> return@onUi mapOf("error" to "écran inconnu : $name")
            }
            if (s != null) {
                if (name != "back" && a.current?.javaClass == s.javaClass && s !is CookScreen) a.back()
                a.push(s)
            }
            mapOf("ok" to true, "screen" to name)
        }
    }

    private fun cookStep(action: String): Any = onUi { a ->
        val cur = a.current as? CookScreen ?: return@onUi mapOf("error" to "la cuisson guidée n'est pas affichée")
        when (action) {
            "next" -> cur.voiceNext()
            "previous" -> cur.voicePrev()
            else -> return@onUi mapOf("error" to "action inconnue")
        }
        mapOf("ok" to true, "step" to cur.stepIndex + 1, "total" to cur.recipe.steps.size)
    }

    /** Applications installées qu'on peut ouvrir (nom affiché → paquet). */
    private fun launchable(): List<Pair<String, String>> {
        val pm = c.packageManager
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(i, 0).map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
            .filter { it.second != c.packageName }.distinctBy { it.second }.sortedBy { it.first.lowercase() }
    }

    private fun norm(s: String) = java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "").replace(Regex("[^a-z0-9]"), "")

    private fun openApp(name: String): Any {
        val apps = launchable()
        val n = norm(name)
        if (n.isEmpty()) return mapOf("apps" to apps.map { it.first })
        val hit = apps.firstOrNull { norm(it.first) == n } ?: apps.firstOrNull { norm(it.first).contains(n) || n.contains(norm(it.first)) }
            ?: return mapOf("error" to "application introuvable", "apps" to apps.map { it.first })
        val launch = c.packageManager.getLaunchIntentForPackage(hit.second) ?: return mapOf("error" to "impossible d'ouvrir ${hit.first}")
        c.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return mapOf("ok" to true, "opened" to hit.first)
    }

    private fun startTimer(input: Map<String, Any?>): Any {
        val seconds = ((input["minutes"] as? Number)?.toDouble() ?: 0.0) * 60 + ((input["seconds"] as? Number)?.toDouble() ?: 0.0)
        if (seconds < 1 || seconds > 24 * 3600) return mapOf("error" to "durée invalide")
        val name = input.str("name").orEmpty().ifBlank { "Minuteur" }
        Timers.edit(c) { b, now -> b.start(name, (seconds * 1000).toLong(), now) }
        return mapOf("ok" to true, "name" to name, "seconds" to seconds.toInt())
    }

    private fun stopTimer(name: String): Any {
        val n = Timers.edit(c) { b, now ->
            val active = b.timers.filter { !it.dismissed && (it.leftMs(now) > 0 || b.ringing(now).any { r -> r.id == it.id }) }
            val target = if (name.isBlank()) active else active.filter { it.name.contains(name, ignoreCase = true) }
            target.forEach { b.remove(it.id) }
            target.size
        }
        return mapOf("stopped" to n)
    }

    private fun shopping(input: Map<String, Any?>): Any {
        when (input.str("action")) {
            "add" -> Shopping.edit(c) { l -> input["items"].list().forEach { l.addText(it.toString()) } }
            "add_recipe" -> {
                val id = input.str("recipe_id").orEmpty()
                val r = find(id)?.second?.get(id) ?: return mapOf("error" to "recette introuvable")
                val servings = (input["servings"] as? Number)?.toInt() ?: r.servings
                val n = Shopping.edit(c) { it.addIngredients(r.title, r.allIngredients, r.servings, servings) }
                return mapOf("ok" to true, "added" to n)
            }
            "remove" -> Shopping.edit(c) { l ->
                val names = input["items"].list().map { it.toString().lowercase() }
                l.items.filter { i -> names.any { i.name.lowercase().contains(it) } }.forEach { l.remove(it.id) }
            }
            "clear_done" -> Shopping.edit(c) { it.clearDone() }
        }
        return mapOf("items" to Shopping.get(c).items.map { (if (it.done) "[pris] " else "") + it.display })
    }

    private fun norm2(s: String) = norm(s)

    /** Musique Spotify jouée par l'enceinte du robot : playlists de la bibliothèque, titres likés, recherche. */
    private fun spotify(input: Map<String, Any?>): Any {
        if (!app.prefs.spotifyEnabled) return mapOf("error" to "Spotify est désactivé dans les réglages")
        SpotifyService.start(c)
        val q = input.str("query").orEmpty()
        val shuffle = input["shuffle"] == true
        when (input.str("action")) {
            "list_playlists" -> return mapOf("playlists" to (SpotifyApi.playlists() ?: return mapOf("error" to "enceinte Spotify non reliée au compte")).map { it.name })
            "play_liked" -> {
                SpotifyApi.shuffle(shuffle)
                return mapOf("ok" to SpotifyApi.play(SpotifyApi.LIKED), "playing" to "titres likés")
            }
            "play_playlist" -> {
                val lists = SpotifyApi.playlists() ?: return mapOf("error" to "enceinte Spotify non reliée au compte")
                val n = norm2(q)
                val hit = lists.firstOrNull { norm2(it.name) == n } ?: lists.firstOrNull { norm2(it.name).contains(n) || (n.isNotEmpty() && n.contains(norm2(it.name))) }
                if (hit != null) {
                    SpotifyApi.shuffle(shuffle)
                    return mapOf("ok" to SpotifyApi.play(hit.uri), "playing" to hit.name, "source" to "bibliothèque")
                }
                val r = SpotifyApi.search(c, q) ?: return mapOf("error" to "playlist introuvable", "playlists" to lists.map { it.name })
                val p = r.playlists.firstOrNull() ?: return mapOf("error" to "playlist introuvable", "playlists" to lists.map { it.name })
                SpotifyApi.shuffle(shuffle)
                return mapOf("ok" to SpotifyApi.play(p.uri), "playing" to p.name, "source" to "recherche Spotify")
            }
            "play" -> {
                val r = SpotifyApi.search(c, q) ?: return mapOf("error" to "recherche Spotify impossible")
                val kind = input.str("kind").orEmpty()
                val pick = when (kind) {
                    "artist" -> r.artists.firstOrNull()
                    "album" -> r.albums.firstOrNull()
                    "playlist" -> r.playlists.firstOrNull()
                    else -> r.tracks.firstOrNull()
                } ?: r.tracks.firstOrNull() ?: return mapOf("error" to "rien trouvé pour « $q »")
                SpotifyApi.shuffle(shuffle)
                return mapOf("ok" to SpotifyApi.play(pick.uri), "playing" to pick.name, "by" to pick.sub, "type" to pick.kind)
            }
        }
        return mapOf("error" to "action inconnue")
    }

    private fun media(action: String): Any {
        val a = when (action) {
            "play" -> MediaRemote.Action.PLAY
            "pause" -> MediaRemote.Action.PAUSE
            "next" -> MediaRemote.Action.NEXT
            "previous" -> MediaRemote.Action.PREV
            "volume_up" -> MediaRemote.Action.VOLUME_UP
            "volume_down" -> MediaRemote.Action.VOLUME_DOWN
            else -> return mapOf("error" to "action inconnue")
        }
        MediaRemote.control(c, a)
        return mapOf("ok" to true)
    }

    private fun machine(action: String): Any = when (action) {
        "pause" -> { app.machine.pause(); mapOf("ok" to true) }
        "stop" -> { app.machine.stop(); mapOf("ok" to true) }
        else -> mapOf("error" to "seuls « pause » et « stop » sont permis : la personne démarre elle-même")
    }

    companion object {
        private fun tool(name: String, description: String, props: Map<String, Any?>, required: List<String> = emptyList()) = linkedMapOf(
            "name" to name, "description" to description,
            "input_schema" to linkedMapOf("type" to "object", "properties" to props, "required" to required),
        )

        private fun p(type: String, description: String, extra: Map<String, Any?> = emptyMap()) =
            linkedMapOf<String, Any?>("type" to type, "description" to description) + extra

        private fun schemaObj(description: String, props: Map<String, Any?>, required: List<String> = emptyList()): Map<String, Any?> =
            linkedMapOf("type" to "object", "description" to description, "properties" to props, "required" to required)

        private fun arr(items: Map<String, Any?>): Map<String, Any?> = linkedMapOf("type" to "array", "items" to items)

        /** Recette au format de Toque (voir RecipeCodec). */
        private val RECIPE_SCHEMA: Map<String, Any?> = schemaObj("recette", linkedMapOf(
            "title" to p("string", "titre"),
            "photo" to p("string", "adresse (https) de la photo principale de la recette, trouvée sur sa page web"),
            "category" to p("string", "catégorie (entrée, plat, dessert, boulangerie…)"),
            "servings" to p("integer", "nombre de personnes"),
            "prepMinutes" to p("integer", "préparation en minutes"),
            "totalMinutes" to p("integer", "durée totale en minutes"),
            "difficulty" to p("integer", "1 facile, 2 moyen, 3 difficile"),
            "tags" to arr(mapOf("type" to "string")),
            "notes" to p("string", "conseils, adaptation au robot, cuisson au four…"),
            "ingredients" to arr(schemaObj("groupe d'ingrédients", linkedMapOf(
                "group" to p("string", "nom du groupe (pâte, garniture…) ou vide"),
                "items" to arr(schemaObj("ingrédient", linkedMapOf(
                    "qty" to p("string", "quantité, ex. 250"),
                    "unit" to p("string", "g, ml, c. à s.…"),
                    "name" to p("string", "ingrédient"),
                    "note" to p("string", "précision"),
                ), listOf("name"))),
            ))),
            "steps" to arr(schemaObj("étape", linkedMapOf(
                "text" to p("string", "instruction de l'étape"),
                "image" to p("string", "adresse (https) de l'image de cette étape sur la page d'origine, si elle existe"),
                "machine" to schemaObj("réglage robot de l'étape, absent si l'étape se fait hors robot", linkedMapOf(
                    "program" to p("string", "manuel, petrir, vapeur, rissoler ou turbo"),
                    "seconds" to p("integer", "durée"),
                    "speed" to p("integer", "vitesse 1 à 10"),
                    "tempC" to p("integer", "température °C, 0 sans chauffe"),
                    "reverse" to p("boolean", "sens inverse"),
                    "accessory" to p("string", "blade ou whisk (fouet)"),
                    "pulses" to p("integer", "impulsions Turbo"),
                ), listOf("program")),
            ), listOf("text"))),
        ), listOf("title", "ingredients", "steps"))

        val DEFINITIONS: List<Map<String, Any?>> = listOf(
            tool("save_recipe", "Enregistre dans « Mes recettes » une recette reçue d'un téléphone, UNIQUEMENT après l'accord de la personne. " +
                "Rédige-la en français (ou dans sa langue d'origine si la personne le préfère), quantités pour le nombre de personnes d'origine. " +
                "Si elle est faisable au robot, mets les réglages dans machine pour les étapes concernées : program manuel (seconds, speed 1 à 10, tempC parmi 0,37,45,50,…,125,130 ; " +
                "au-dessus de 60 °C vitesse 3 au plus ; reverse=true pour remuer sans hacher, vitesse 3 au plus ; vitesse 7 à 10 : 15 min au plus), petrir (seconds ≤ 120), vapeur, rissoler (seconds ≤ 840), turbo (pulses). " +
                "Les étapes hors robot (four, poêle, repos…) n'ont pas de machine.", mapOf(
                "recipe" to RECIPE_SCHEMA,
                "favorite" to p("boolean", "ajouter aussi aux favoris"),
                "open" to p("boolean", "ouvrir la recette à l'écran (par défaut oui)"),
            ), listOf("recipe")),
            tool("read_web_page", "Lit le contenu d'une page web (recette en ligne) : données de recette structurées si le site en a, sinon le texte. " +
                "À utiliser après la recherche web pour lire une recette trouvée, notamment quand un document imprimé reçu est vide.",
                mapOf("url" to p("string", "adresse de la page")), listOf("url")),
            tool("search_recipes", "Cherche dans toutes les recettes du robot (Lidl et Thermomix FR et PL, Ania Gotuje, Kwestia Smaku, Mes recettes). Requête en mots-clés (plat, ingrédient, type) ; vide = recettes au hasard (avec favorites_only pour les favoris).", mapOf(
                "query" to p("string", "mots-clés, ex. « poulet curry », « soupe », « dessert chocolat » ; en polonais pour les recettes PL"),
                "max_minutes" to p("integer", "durée totale maximale"),
                "favorites_only" to p("boolean", "seulement les favoris de la famille"),
                "source" to p("string", "filtre : « Lidl », « Thermomix », « FR », « PL », « Ania » ou « Kwestia » (recettes polonaises d'aniagotuje.pl et kwestiasmaku.com, en polonais : traduis-les)"),
                "limit" to p("integer", "nombre de résultats (8 par défaut)"),
            )),
            tool("recipes_with_ingredients", "Recettes réalisables avec des ingrédients donnés (« j'ai des courgettes et du riz »).", mapOf(
                "ingredients" to p("array", "ingrédients", mapOf("items" to mapOf("type" to "string"))),
            ), listOf("ingredients")),
            tool("get_recipe", "Détail d'une recette : ingrédients, étapes, durées.", mapOf("id" to p("string", "id de la recette")), listOf("id")),
            tool("cooking_history", "Recettes cuisinées récemment sur le robot, de la plus récente à la plus ancienne.", mapOf(
                "limit" to p("integer", "nombre d'entrées (20 par défaut)"),
            )),
            tool("open_recipe", "Ouvre une recette à l'écran du robot (la personne lance ensuite la cuisson elle-même).", mapOf("id" to p("string", "id de la recette")), listOf("id")),
            tool("open_screen", "Ouvre un écran de l'appli du robot : accueil, retour, recettes, favoris, recettes Thermomix, recherche Cookidoo, liste de courses, minuteurs, cuisson manuelle, programmes, balance, médias, Spotify, réglages, ou la cuisson guidée de la recette affichée.", mapOf(
                "screen" to p("string", "écran", mapOf("enum" to listOf("home", "back", "recipes", "favorites", "thermomix_recipes", "polish_recipes", "cookidoo_search",
                    "shopping_list", "timers", "manual_cooking", "programs", "scale", "media", "spotify", "spotify_library", "settings", "guided_cooking"))),
                "query" to p("string", "texte de recherche (cookidoo_search)"),
            ), listOf("screen")),
            tool("open_app", "Ouvre une autre application installée sur le robot (NewPipe, Legimi, Play Store, navigateur…), par son nom. Sans nom : liste des applis.", mapOf(
                "name" to p("string", "nom de l'application"),
            ), listOf("name")),
            tool("list_apps", "Liste les applications installées qu'on peut ouvrir.", mapOf()),
            tool("cook_step", "En cuisson guidée : passe à l'étape suivante ou revient à la précédente (n'exécute rien sur la machine).", mapOf(
                "action" to p("string", "next ou previous", mapOf("enum" to listOf("next", "previous"))),
            ), listOf("action")),
            tool("spotify", "Joue de la musique Spotify sur le robot : une playlist de la bibliothèque (par son nom), les titres likés, ou n'importe quel titre, artiste, album ou playlist du catalogue. Pour mettre en pause, passer ou changer le volume, utilise media.", mapOf(
                "action" to p("string", "play (recherche catalogue), play_playlist, play_liked ou list_playlists", mapOf("enum" to listOf("play", "play_playlist", "play_liked", "list_playlists"))),
                "query" to p("string", "titre, artiste, album ou nom de playlist"),
                "kind" to p("string", "pour play : track, artist, album ou playlist", mapOf("enum" to listOf("track", "artist", "album", "playlist"))),
                "shuffle" to p("boolean", "lecture aléatoire"),
            ), listOf("action")),
            tool("start_timer", "Lance un minuteur de cuisine.", mapOf(
                "name" to p("string", "nom, ex. « Pâtes »"), "minutes" to p("number", "minutes"), "seconds" to p("number", "secondes en plus"),
            )),
            tool("stop_timer", "Arrête un minuteur (tous si aucun nom).", mapOf("name" to p("string", "nom du minuteur"))),
            tool("shopping_list", "Liste de courses : lire, ajouter des articles, ajouter les ingrédients d'une recette, retirer, vider les articles pris. Renvoie la liste.", mapOf(
                "action" to p("string", "read, add, add_recipe, remove ou clear_done", mapOf("enum" to listOf("read", "add", "add_recipe", "remove", "clear_done"))),
                "items" to p("array", "articles (add, remove)", mapOf("items" to mapOf("type" to "string"))),
                "recipe_id" to p("string", "recette (add_recipe)"),
                "servings" to p("integer", "nombre de personnes (add_recipe)"),
            ), listOf("action")),
            tool("media", "Commande la musique ou la vidéo en cours (Spotify, NewPipe…).", mapOf(
                "action" to p("string", "action", mapOf("enum" to listOf("play", "pause", "next", "previous", "volume_up", "volume_down"))),
            ), listOf("action")),
            tool("machine", "Met en pause ou arrête le programme de cuisson en cours. Démarrer est impossible.", mapOf(
                "action" to p("string", "pause ou stop", mapOf("enum" to listOf("pause", "stop"))),
            ), listOf("action")),
        )
    }
}
