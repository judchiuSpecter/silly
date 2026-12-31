package dev.photohub.desktop

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.photohub.shared.data.MediaRepository
import dev.photohub.shared.data.PhotoActionsController
import dev.photohub.shared.data.TimelineController
import dev.photohub.shared.db.MediaItem
import java.io.File
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking

/**
 * Local-only control API for automating Silly from the same machine.
 *
 * Binds to 127.0.0.1 only. If SILLY_API_TOKEN is set, requests must include
 * header `X-Silly-Token: <token>`.
 */
class LocalControlApi(
    private val repository: MediaRepository,
    private val actions: PhotoActionsController,
    private val timeline: TimelineController,
    private val port: Int = System.getenv("SILLY_API_PORT")?.toIntOrNull() ?: 17823,
    private val token: String? = System.getenv("SILLY_API_TOKEN")?.takeIf { it.isNotBlank() },
) {
    private var server: HttpServer? = null

    fun start(): Int {
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", port), 0)
        http.createContext("/health") { ex -> handle(ex) { ok("silly api") } }
        http.createContext("/sources") { ex -> handle(ex) { listSources() } }
        http.createContext("/items") { ex -> handle(ex) { listItems(ex) } }
        http.createContext("/actions/status") { ex -> handle(ex) { actionStatus() } }
        http.createContext("/actions/move") { ex -> handle(ex) { move(ex) } }
        http.createContext("/actions/delete") { ex -> handle(ex) { deleteItems(ex) } }
        http.createContext("/actions/purge") { ex -> handle(ex) { purgeExpired(ex) } }
        http.createContext("/actions/backfill-thumbnails") { ex -> handle(ex) { backfillThumbnails(ex) } }
        http.createContext("/actions/backfill-mega-dates") { ex -> handle(ex) { backfillMegaDates(ex) } }
        http.createContext("/actions/test-attach-mega-thumbnail") { ex -> handle(ex) { testAttachMegaThumbnail(ex) } }
        http.createContext("/actions/test-fetch-mega-thumbnail") { ex -> handle(ex) { testFetchMegaThumbnail(ex) } }
        http.executor = Executors.newFixedThreadPool(4) { r ->
            Thread(r, "silly-local-api").apply { isDaemon = true }
        }
        http.start()
        server = http
        val actual = http.address.port
        val portFile = File(System.getProperty("user.home"), ".local/share/PhotoHub/api.port")
        portFile.parentFile?.mkdirs()
        portFile.writeText(actual.toString())
        println("Silly local API listening on http://127.0.0.1:$actual")
        return actual
    }

    fun stop() {
        runCatching { File(System.getProperty("user.home"), ".local/share/PhotoHub/api.port").delete() }
        server?.stop(0)
        server = null
    }

    private fun handle(ex: HttpExchange, block: () -> String) {
        try {
            if (token != null && ex.requestHeaders.getFirst("X-Silly-Token") != token) {
                respond(ex, 401, err("unauthorized"))
                return
            }
            respond(ex, 200, block())
        } catch (t: Throwable) {
            respond(ex, 400, err(t.message ?: t.toString()))
        } finally {
            runCatching { ex.close() }
        }
    }

    private fun respond(ex: HttpExchange, code: Int, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        ex.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun listSources(): String {
        val items = repository.allSources().joinToString(",") {
            obj(
                "id" to j(it.id),
                "type" to j(it.type.name),
                "displayName" to j(it.displayName),
                "enabled" to it.enabled.toString(),
                "isUploadTarget" to it.isUploadTarget.toString(),
                "isMoveTarget" to it.isMoveTarget.toString(),
                "itemCount" to repository.itemsBySource(it.id).size.toString(),
            )
        }
        return obj("ok" to "true", "sources" to "[$items]")
    }

    private fun listItems(ex: HttpExchange): String {
        val q = query(ex.requestURI.rawQuery)
        val sourceId = q["sourceId"]
        val type = q["type"]
        val limit = q["limit"]?.toIntOrNull() ?: 100000
        val offset = q["offset"]?.toIntOrNull() ?: 0
        val nameContains = q["nameContains"]?.lowercase()
        val items = when {
            sourceId != null -> repository.itemsBySource(sourceId)
            else -> repository.timelinePage(limit.toLong(), offset.toLong())
        }
        val filtered = items.asSequence()
            .filter { item -> type == null || type.uppercase() == "ANY" || (type.uppercase() == "VIDEO") == (item.isVideo == 1L) }
            .filter { item -> nameContains == null || item.displayName.lowercase().contains(nameContains) }
            .drop(offset)
            .take(limit)
            .map { it.toDtoJson() }
            .toList()
        return obj("ok" to "true", "count" to filtered.size.toString(), "items" to "[${filtered.joinToString(",")}]")
    }

    private fun actionStatus(): String {
        val s = actions.state.value
        return obj("ok" to "true", "running" to s.running.toString(), "message" to j(s.message))
    }

    private fun move(ex: HttpExchange): String {
        require(ex.requestMethod.equals("POST", ignoreCase = true)) { "POST required" }
        val body = ex.requestBody.readBytes().toString(StandardCharsets.UTF_8)
        val req = parseJsonMap(body)
        val destinationId = req["destinationId"]?.asString() ?: error("destinationId required")
        val itemIds = req["itemIds"]?.asStringList()
        val sourceId = req["sourceId"]?.asString()
        val type = req["type"]?.asString()
        val nameContains = req["nameContains"]?.asString()
        val limit = req["limit"]?.asInt()
        val items = when {
            !itemIds.isNullOrEmpty() -> repository.itemsByIds(itemIds)
            !sourceId.isNullOrBlank() -> {
                var fromSource = repository.itemsBySource(sourceId)
                if (!type.isNullOrBlank() && type.uppercase() != "ANY") {
                    val wantVideo = type.uppercase() == "VIDEO"
                    fromSource = fromSource.filter { (it.isVideo == 1L) == wantVideo }
                }
                if (!nameContains.isNullOrBlank()) {
                    val needle = nameContains.lowercase()
                    fromSource = fromSource.filter { it.displayName.lowercase().contains(needle) }
                }
                fromSource.take(limit ?: Int.MAX_VALUE)
            }
            else -> error("Provide itemIds or sourceId")
        }
        if (items.isEmpty()) return obj("ok" to "true", "started" to "false", "requested" to "0", "message" to j("no matching items"))
        if (actions.state.value.running) return obj("ok" to "false", "started" to "false", "requested" to items.size.toString(), "message" to j("another action is already running"))
        val outcome = runBlocking { actions.move(items, destinationId).getOrThrow() }
        return obj(
            "ok" to (outcome.failed == 0).toString(),
            "started" to "true",
            "requested" to items.size.toString(),
            "succeeded" to outcome.succeeded.toString(),
            "failed" to outcome.failed.toString(),
            "message" to j(outcome.text),
        )
    }

    /**
     * Soft-deletes into Trash, same as the in-app Delete action — not an
     * immediate/permanent delete. Automation that needs the item gone right
     * away (bypassing the 24h undo window) should follow up with
     * [purgeExpired], or wait for the daily sweep.
     */
    private fun deleteItems(ex: HttpExchange): String {
        require(ex.requestMethod.equals("POST", ignoreCase = true)) { "POST required" }
        val body = ex.requestBody.readBytes().toString(StandardCharsets.UTF_8)
        val req = parseJsonMap(body)
        val itemIds = req["itemIds"]?.asStringList()
        val sourceId = req["sourceId"]?.asString()
        val items = when {
            !itemIds.isNullOrEmpty() -> repository.itemsByIds(itemIds)
            !sourceId.isNullOrBlank() -> repository.itemsBySource(sourceId)
            else -> error("Provide itemIds or sourceId")
        }
        if (items.isEmpty()) return obj("ok" to "true", "started" to "false", "requested" to "0", "message" to j("no matching items"))
        if (actions.state.value.running) return obj("ok" to "false", "started" to "false", "requested" to items.size.toString(), "message" to j("another action is already running"))
        val outcome = runBlocking { actions.delete(items).getOrThrow() }
        return obj(
            "ok" to (outcome.failed == 0).toString(),
            "started" to "true",
            "requested" to items.size.toString(),
            "succeeded" to outcome.succeeded.toString(),
            "failed" to outcome.failed.toString(),
            "message" to j(outcome.text),
        )
    }

    /**
     * Runs the retention sweep immediately: anything already past the 24h
     * window is deleted for real right now, rather than waiting for the
     * daily background job. Items still inside the window are untouched.
     */
    private fun purgeExpired(ex: HttpExchange): String {
        require(ex.requestMethod.equals("POST", ignoreCase = true)) { "POST required" }
        if (actions.state.value.running) return obj("ok" to "false", "started" to "false", "message" to j("another action is already running"))
        val outcome = runBlocking { actions.purgeExpired().getOrThrow() }
        return obj(
            "ok" to (outcome.failed == 0).toString(),
            "started" to "true",
            "succeeded" to outcome.succeeded.toString(),
            "failed" to outcome.failed.toString(),
            "message" to j(outcome.text),
        )
    }

    /**
     * One-off catch-up for a MEGA/NAS source's thumbnail backlog, ignoring the
     * per-refresh cap that keeps the periodic background sync from turning
     * into a multi-gigabyte download. Meant to be run by hand after connecting
     * a large account or after a thumbnailing fix, not on a schedule.
     */
    private fun backfillThumbnails(ex: HttpExchange): String {
        require(ex.requestMethod.equals("POST", ignoreCase = true)) { "POST required" }
        val body = ex.requestBody.readBytes().toString(StandardCharsets.UTF_8)
        val req = parseJsonMap(body)
        val sourceId = req["sourceId"]?.asString() ?: error("sourceId required")
        val stats = runBlocking { timeline.backfillThumbnails(sourceId) }
        return obj(
            "ok" to "true",
            "generated" to stats.generated.toString(),
            "reused" to stats.reused.toString(),
            "failed" to stats.failed.toString(),
        )
    }

    /**
     * One-off, opt-in catch-up for a MEGA source's remaining undated items:
     * downloads each one whose filename/manifest gave no date and reads real
     * EXIF instead. Unlike [backfillThumbnails] this costs a full download
     * per remaining item, so it is meant to be run by hand (or from a script)
     * rather than on any schedule. `limit` bounds how many items are scanned
     * in one call, so a very large backlog can be worked through in batches.
     *
     * Writes `mega-date-backfill-progress.txt` after every item (one line,
     * overwritten each time) so an external watchdog can detect a stalled
     * call and restart the app without needing to inspect the database —
     * the same role [backfillThumbnails]'s republish plays for the UI.
     */
    private fun backfillMegaDates(ex: HttpExchange): String {
        require(ex.requestMethod.equals("POST", ignoreCase = true)) { "POST required" }
        val body = ex.requestBody.readBytes().toString(StandardCharsets.UTF_8)
        val req = parseJsonMap(body)
        val sourceId = req["sourceId"]?.asString() ?: error("sourceId required")
        val limit = req["limit"]?.asInt() ?: Int.MAX_VALUE
        val progressFile = File(System.getProperty("user.home"), ".local/share/PhotoHub/mega-date-backfill-progress.txt")
        progressFile.parentFile?.mkdirs()
        val stats = runBlocking {
            timeline.backfillMegaDatesFromExif(sourceId, limit) { scanned ->
                runCatching { progressFile.writeText("scanned=$scanned at=${System.currentTimeMillis()}\n") }
            }
        }
        return obj(
            "ok" to "true",
            "scanned" to stats.scanned.toString(),
            "updated" to stats.updated.toString(),
            "stillUnknown" to stats.stillUnknown.toString(),
            "failed" to stats.failed.toString(),
        )
    }

    /**
     * One-off prototype endpoint: attaches a resident thumbnail attribute to
     * a single MEGA node, to verify the write path before trusting it in the
     * bulk backfill. Not meant to be called as part of any regular flow.
     */
    private fun testAttachMegaThumbnail(ex: HttpExchange): String {
        require(ex.requestMethod.equals("POST", ignoreCase = true)) { "POST required" }
        val body = ex.requestBody.readBytes().toString(StandardCharsets.UTF_8)
        val req = parseJsonMap(body)
        val sourceId = req["sourceId"]?.asString() ?: error("sourceId required")
        val remoteId = req["remoteId"]?.asString() ?: error("remoteId required")
        val message = runBlocking { timeline.testAttachMegaThumbnail(sourceId, remoteId) }
        return obj("ok" to "true", "message" to j(message))
    }

    /**
     * One-off prototype endpoint: fetches back a resident thumbnail
     * attribute from a single MEGA node, to verify the read path before
     * trusting it in [MegaSource.fetchThumbnail]'s normal flow.
     */
    private fun testFetchMegaThumbnail(ex: HttpExchange): String {
        require(ex.requestMethod.equals("POST", ignoreCase = true)) { "POST required" }
        val body = ex.requestBody.readBytes().toString(StandardCharsets.UTF_8)
        val req = parseJsonMap(body)
        val sourceId = req["sourceId"]?.asString() ?: error("sourceId required")
        val remoteId = req["remoteId"]?.asString() ?: error("remoteId required")
        val message = runBlocking { timeline.testFetchMegaThumbnail(sourceId, remoteId) }
        return obj("ok" to "true", "message" to j(message))
    }

    private fun query(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        return raw.split('&').mapNotNull { part ->
            val idx = part.indexOf('=')
            if (idx < 0) part to "" else part.substring(0, idx) to URLDecoder.decode(part.substring(idx + 1), StandardCharsets.UTF_8)
        }.toMap()
    }

    private fun MediaItem.toDtoJson() = obj(
        "id" to j(id),
        "sourceId" to j(sourceId),
        "remoteId" to j(remoteId),
        "displayName" to j(displayName),
        "mimeType" to j(mimeType),
        "isVideo" to (isVideo == 1L).toString(),
        "sizeBytes" to sizeBytes.toString(),
        "dateTaken" to dateTaken.toString(),
        "syncState" to j(syncState),
    )
}

private fun ok(message: String) = obj("ok" to "true", "message" to j(message))
private fun err(message: String) = obj("ok" to "false", "message" to j(message))
private fun obj(vararg pairs: Pair<String, String>) = pairs.joinToString(",", "{", "}") { (k, v) -> "${j(k)}:$v" }
private fun j(v: String?): String = if (v == null) "null" else "\"" + v
    .replace("\\", "\\\\")
    .replace("\"", "\\\"")
    .replace("\n", "\\n")
    .replace("\r", "\\r")
    .replace("\t", "\\t") + "\""

// Tiny JSON parser for flat request bodies used by this local API.
private sealed interface Jv {
    fun asString(): String? = (this as? Js)?.v
    fun asInt(): Int? = asString()?.toIntOrNull() ?: (this as? Jn)?.v?.toInt()
    fun asStringList(): List<String>? = (this as? Ja)?.v?.mapNotNull { it.asString() }
}
private data class Js(val v: String) : Jv
private data class Jn(val v: Long) : Jv
private data class Jb(val v: Boolean) : Jv
private data class Ja(val v: List<Jv>) : Jv
private data class Jo(val v: Map<String, Jv>) : Jv
private object JNull : Jv

private fun parseJsonMap(s: String): Map<String, Jv> {
    val p = Jp(s.trim())
    val v = p.parseValue()
    return (v as? Jo)?.v ?: emptyMap()
}
private class Jp(private val s: String) {
    var i = 0
    fun parseValue(): Jv {
        ws()
        return when (s.getOrNull(i)) {
            '{' -> parseObj()
            '[' -> parseArr()
            '"' -> Js(parseStr())
            't' -> { i += 4; Jb(true) }
            'f' -> { i += 5; Jb(false) }
            'n' -> { i += 4; JNull }
            '-', in '0'..'9' -> parseNum()
            else -> error("unexpected json at $i")
        }
    }
    private fun parseObj(): Jo {
        i++; ws(); val m = linkedMapOf<String, Jv>()
        if (s.getOrNull(i) == '}') { i++; return Jo(m) }
        while (true) {
            ws(); val k = parseStr(); ws(); expect(':'); val v = parseValue(); m[k] = v; ws()
            when (s.getOrNull(i)) { ',' -> { i++; continue }; '}' -> { i++; break }; else -> error("expected , or } at $i") }
        }
        return Jo(m)
    }
    private fun parseArr(): Ja {
        i++; ws(); val out = mutableListOf<Jv>()
        if (s.getOrNull(i) == ']') { i++; return Ja(out) }
        while (true) {
            out += parseValue(); ws()
            when (s.getOrNull(i)) { ',' -> { i++; continue }; ']' -> { i++; break }; else -> error("expected , or ] at $i") }
        }
        return Ja(out)
    }
    private fun parseStr(): String {
        expect('"'); val b = StringBuilder()
        while (i < s.length) {
            val c = s[i++]
            if (c == '"') return b.toString()
            if (c == '\\') {
                when (val e = s[i++]) {
                    '"','\\','/' -> b.append(e)
                    'n' -> b.append('\n'); 'r' -> b.append('\r'); 't' -> b.append('\t'); 'b' -> b.append('\b'); 'f' -> b.append('\u000C')
                    'u' -> { b.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                    else -> b.append(e)
                }
            } else b.append(c)
        }
        error("unterminated string")
    }
    private fun parseNum(): Jn {
        val start = i; if (s[i] == '-') i++
        while (i < s.length && s[i].isDigit()) i++
        if (i < s.length && s[i] == '.') { i++; while (i < s.length && s[i].isDigit()) i++ }
        return Jn(s.substring(start, i).toDouble().toLong())
    }
    private fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
    private fun expect(c: Char) { if (s.getOrNull(i) != c) error("expected $c at $i"); i++ }
}
