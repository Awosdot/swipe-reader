package com.awoo.superglider

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.LruCache
import android.view.ViewGroup
import java.io.File
import java.util.concurrent.Executors

const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

data class Parsed(val key: String, val name: String, val episode: Int?, val label: String?)

/** Works out which series a file belongs to and which episode it is, from the file name alone. */
object SeriesParser {
    private val season = Regex("""\b[sS](\d{1,2})\s*[eE](\d{1,4})\b""")
    private val word = Regex(
        """\b(?:episode|ep|chapter|chap|ch|part|pt|vol|volume|book|issue)\b[\s#:\-]*0*(\d{1,4})""",
        RegexOption.IGNORE_CASE
    )
    // Telegram channel style: "[001] Title" or "[Ch][024] Title"
    private val bracket = Regex("""\[\s*0*(\d{1,4})\s*\]""")
    private val tags = Regex("""\[[^\]]*\]""")
    private val handles = Regex("""@\S+""")
    private val hash = Regex("""#\s*0*(\d{1,4})""")
    private val paren = Regex("""\(\s*0*(\d{1,4})\s*\)""")
    private val trailing = Regex("""(?<!\d)0*(\d{1,4})\s*$""")
    private val junk = charArrayOf(' ', '-', ':', '#', '(', ')', ',', '[', ']')
    private val spaces = Regex("\\s+")
    private val nonAlnum = Regex("[^\\p{L}\\p{N}]+")

    fun parse(fileName: String): Parsed {
        val base = fileName.substringBeforeLast('.')
            .replace('_', ' ').replace('.', ' ')
            .replace(spaces, " ").trim()
        var ep: Int? = null
        var label: String? = null
        var range: IntRange? = null
        val s = season.find(base)
        if (s != null) {
            val sn = s.groupValues[1].toInt()
            val en = s.groupValues[2].toInt()
            ep = sn * 10000 + en
            label = "S%02dE%02d".format(sn, en)
            range = s.range
        } else {
            for (p in listOf(bracket, word, hash, paren, trailing)) {
                val m = p.find(base) ?: continue
                val n = m.groupValues[1].toIntOrNull() ?: continue
                ep = n
                label = "Episode $n"
                range = m.range
                break
            }
        }
        val rest = if (range != null) base.removeRange(range) else base
        // Drop channel tags like [MW], [Ch] and @handles so only the title is left
        val cleaned = rest.replace(tags, " ").replace(handles, " ")
        val name = cleaned.trim(*junk).replace(spaces, " ").ifEmpty { base }
        // Telegram cuts long titles and swaps apostrophes for spaces, so match on the first 20 letters only
        val key = name.lowercase().replace(nonAlnum, "").take(20)
        return Parsed(if (key.isEmpty()) base.lowercase() else key, name, ep, label)
    }
}

data class Pdf(val file: File, val modified: Long) {
    val info: Parsed = SeriesParser.parse(file.name)
}

/** One shelf card: every downloaded episode of the same title, in episode order. */
data class Series(
    val key: String,
    val name: String,
    val episodes: List<Pdf>,
    val group: String? = null, // group id when this card is a hand made group
    val books: Int = 1         // how many titles are inside the group
)

class PdfStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("super_glider", Context.MODE_PRIVATE)

    /** Folder the user picked, or null for automatic mode. */
    fun chosenFolder(): File? =
        prefs.getString("folder", null)?.let { File(it) }?.takeIf { it.isDirectory }

    fun setChosenFolder(f: File?) {
        val e = prefs.edit()
        if (f == null) e.remove("folder") else e.putString("folder", f.path)
        e.apply()
    }

    /** Places Telegram and its forks usually put downloads (automatic mode). */
    fun candidates(): List<File> {
        val root = Environment.getExternalStorageDirectory()
        return listOf(
            "Telegram/Telegram Files",
            "Telegram/Telegram Documents",
            "Android/data/org.telegram.messenger/files/Telegram/Telegram Documents",
            "Android/data/org.telegram.messenger.web/files/Telegram/Telegram Documents",
            "Android/data/org.telegram.plus/files/Telegram/Telegram Documents",
            "Android/data/org.thunderdog.challegram/files/documents",
            "Android/data/org.thunderdog.challegram/files/Telegram/Telegram Documents",
            "Download/Telegram"
        ).map { File(root, it) }
    }

    /** Chosen folder if set, otherwise every automatic location that exists. */
    fun folders(): List<File> {
        val c = chosenFolder()
        return if (c != null) listOf(c) else candidates().filter { it.isDirectory }
    }

    /** Human readable list of where the app is looking, for the empty screen. */
    fun describe(): String {
        val c = chosenFolder()
        if (c != null) return c.path
        val found = candidates().filter { it.isDirectory }
        return if (found.isEmpty()) "No Telegram folder found on this device"
        else found.joinToString("\n") { it.path }
    }

    private fun collect(dir: File, depth: Int, cutoff: Long, out: MutableList<Pdf>) {
        val files = dir.listFiles() ?: return
        for (f in files) {
            if (f.isFile) {
                if (f.length() > 0 && f.name.endsWith(".pdf", ignoreCase = true) &&
                    f.lastModified() < cutoff
                ) {
                    out.add(Pdf(f, f.lastModified()))
                }
            } else if (f.isDirectory && depth > 0 && !f.name.startsWith(".")) {
                collect(f, depth - 1, cutoff, out)
            }
        }
    }

    /** Finished PDFs only: non-empty and not written to in the last 2 seconds. Looks 2 levels deep. */
    fun scan(): List<Pdf> {
        val cutoff = System.currentTimeMillis() - 2000
        val out = ArrayList<Pdf>()
        for (dir in folders()) collect(dir, 2, cutoff, out)
        return out.distinctBy { it.file.path }
    }

    fun orderMode(): String = prefs.getString("order", "series") ?: "series"

    fun setOrderMode(m: String) {
        prefs.edit().putString("order", m).apply()
    }

    /**
     * Series order: files are grouped by series, episodes run 1, 2, 3 whatever order they were
     * downloaded in. Series with something unread come first, most recently downloaded first.
     * Download order: unread first, newest first.
     */
    fun queue(): List<Pdf> {
        val all = scan()
        val groups = all.groupBy { gkey(it) }.values.toList()
        val ordered = groups.sortedWith(
            compareBy<List<Pdf>>(
                { g -> g.all { isRead(it.file) } },
                { g -> -g.maxOf { it.modified } }
            )
        )
        return ordered.flatMap { g -> orderEpisodes(g, groupIdOf(g.first())) }
    }

    // Hand made groups. A group is a virtual folder: nothing is moved on disk.
    // gm:<title key> = group id, gname:<id> = name, gmo:<id> = titles in the order they were added,
    // go:<id> = "ep" (mix by episode number) or "book" (one title after another)

    private fun groupIdOf(p: Pdf): String? = prefs.getString("gm:" + p.info.key, null)

    private fun gkey(p: Pdf): String = groupIdOf(p)?.let { "g:$it" } ?: p.info.key

    private fun members(id: String): List<String> =
        (prefs.getString("gmo:$id", "") ?: "").split("|").filter { it.isNotEmpty() }

    fun groupOrder(id: String): String = prefs.getString("go:$id", "ep") ?: "ep"

    fun setGroupOrder(id: String, mode: String) {
        prefs.edit().putString("go:$id", mode).apply()
    }

    private fun orderEpisodes(g: List<Pdf>, gid: String?): List<Pdf> {
        if (gid != null && groupOrder(gid) == "book") {
            val order = members(gid)
            return g.sortedWith(
                compareBy<Pdf>(
                    { p -> order.indexOf(p.info.key).let { if (it < 0) Int.MAX_VALUE else it } },
                    { it.info.episode ?: Int.MAX_VALUE },
                    { it.modified }
                )
            )
        }
        return g.sortedWith(compareBy<Pdf>({ it.info.episode ?: Int.MAX_VALUE }, { it.modified }, { it.file.name }))
    }

    /** Every episode that reads together with this file, in reading order. */
    fun episodesOf(f: File): List<Pdf> {
        val all = scan()
        val me = all.firstOrNull { it.file.path == f.path } ?: Pdf(f, f.lastModified())
        val key = gkey(me)
        val mine = all.filter { gkey(it) == key }
        return orderEpisodes(mine, groupIdOf(me))
    }

    /** Put these shelf cards into one group. If one of them is already a group, the others join it. */
    fun groupSeries(cards: List<Series>, name: String) {
        val existing = cards.mapNotNull { it.group }.distinct()
        val id = existing.firstOrNull() ?: java.lang.Long.toHexString(System.currentTimeMillis())
        val keys = ArrayList<String>()
        for (c in cards) {
            if (c.group != null) keys.addAll(members(c.group)) else keys.add(c.key)
        }
        val e = prefs.edit()
        for (k in keys.distinct()) e.putString("gm:$k", id)
        e.putString("gname:$id", name)
        e.putString("gmo:$id", keys.distinct().joinToString("|"))
        for (old in existing.drop(1)) e.remove("gname:$old").remove("gmo:$old").remove("go:$old").remove("last:g:$old")
        e.apply()
    }

    fun ungroup(id: String) {
        val e = prefs.edit()
        for (k in members(id)) if (prefs.getString("gm:$k", null) == id) e.remove("gm:$k")
        e.remove("gname:$id").remove("gmo:$id").remove("go:$id").remove("last:g:$id")
        e.apply()
    }

    fun renameGroup(id: String, name: String) {
        prefs.edit().putString("gname:$id", name).apply()
    }

    /** The next unread file after this one: next episode first, then the next series. */
    fun nextUnread(current: File): Pdf? {
        val q = queue()
        val i = q.indexOfFirst { it.file.path == current.path }
        if (i < 0) {
            return q.firstOrNull { it.file.path != current.path && !isRead(it.file) }
        }
        return q.drop(i + 1).firstOrNull { !isRead(it.file) }
            ?: q.take(i).firstOrNull { !isRead(it.file) }
    }

    fun sortMode(): String = prefs.getString("sort", "recent") ?: "recent"

    fun setSortMode(m: String) {
        prefs.edit().putString("sort", m).apply()
    }

    /** The shelf: one entry per title. Recent puts unfinished series with new downloads first. */
    fun series(): List<Series> {
        val list = scan().groupBy { gkey(it) }.map { (k, g) ->
            val gid = if (k.startsWith("g:")) k.substring(2) else null
            val eps = orderEpisodes(g, gid)
            if (gid != null) {
                Series(k, prefs.getString("gname:$gid", "Group") ?: "Group", eps, gid, g.map { it.info.key }.distinct().size)
            } else {
                Series(k, g.maxByOrNull { it.info.name.length }!!.info.name, eps)
            }
        }
        return if (sortMode() == "az") {
            list.sortedBy { it.name.lowercase() }
        } else {
            list.sortedWith(
                compareBy<Series>(
                    { s -> s.episodes.all { isRead(it.file) } },
                    { s -> -s.episodes.maxOf { it.modified } }
                )
            )
        }
    }

    /** Remember which episode of a series was opened last. */
    fun setLast(f: File) {
        val parsed = SeriesParser.parse(f.name).key
        val e = prefs.edit().putString("last:$parsed", f.path)
        prefs.getString("gm:$parsed", null)?.let { e.putString("last:g:$it", f.path) }
        e.apply()
    }

    /** Where a tap on a shelf card should land: resume the open episode, else the next one, else episode 1. */
    fun continueEpisode(s: Series): Pdf {
        val lastPath = prefs.getString("last:" + s.key, null)
        val idx = s.episodes.indexOfFirst { it.file.path == lastPath }
        if (idx >= 0) {
            val cur = s.episodes[idx]
            if (!isRead(cur.file)) return cur
            s.episodes.getOrNull(idx + 1)?.let { return it }
        }
        return s.episodes.firstOrNull { !isRead(it.file) } ?: s.episodes.first()
    }

    /** Next episode by number in the same series (even if already read), then the next unread series. */
    fun nextEpisode(current: File): Pdf? {
        val eps = episodesOf(current)
        val i = eps.indexOfFirst { it.file.path == current.path }
        if (i >= 0 && i + 1 < eps.size) return eps[i + 1]
        return nextUnread(current)
    }

    /** Series name, episodes read, episodes in the library. */
    fun seriesProgress(f: File): Triple<String, Int, Int> {
        val info = SeriesParser.parse(f.name)
        val same = episodesOf(f)
        return Triple(info.name, same.count { isRead(it.file) }, same.size)
    }

    // Reading stats, all stored on the device only

    private fun today(): String = java.time.LocalDate.now().toString()

    private fun days(): List<Long> =
        (prefs.getStringSet("days", emptySet()) ?: emptySet())
            .mapNotNull { runCatching { java.time.LocalDate.parse(it).toEpochDay() }.getOrNull() }
            .sorted()

    fun touchToday() {
        val set = HashSet(prefs.getStringSet("days", emptySet()) ?: emptySet())
        if (set.add(today())) prefs.edit().putStringSet("days", set).apply()
    }

    fun recordFinish(f: File, pages: Int) {
        prefs.edit()
            .putInt("finishes", prefs.getInt("finishes", 0) + 1)
            .putInt("pages", prefs.getInt("pages", 0) + pages)
            .putInt("c:" + f.path, prefs.getInt("c:" + f.path, 0) + 1)
            .apply()
        touchToday()
    }

    fun streak(): Int {
        val d = days().toSet()
        var day = java.time.LocalDate.now().toEpochDay()
        if (day !in d) day -= 1
        var n = 0
        while (day in d) {
            n++
            day--
        }
        return n
    }

    fun bestStreak(): Int {
        var best = 0
        var run = 0
        var prev = Long.MIN_VALUE
        for (x in days()) {
            run = if (x == prev + 1) run + 1 else 1
            if (run > best) best = run
            prev = x
        }
        return best
    }

    /** Reading time is an estimate: time between touches and scrolls, with long gaps capped. */
    fun addReadingMs(ms: Long) {
        if (ms <= 0L) return
        val k = "t:" + today()
        prefs.edit()
            .putLong("ms", prefs.getLong("ms", 0L) + ms)
            .putLong(k, prefs.getLong(k, 0L) + ms)
            .apply()
    }

    fun readingMsToday(): Long = prefs.getLong("t:" + today(), 0L)

    fun readingMsTotal(): Long = prefs.getLong("ms", 0L)

    private fun fmtTime(ms: Long): String {
        val m = ms / 60000L
        return when {
            ms <= 0L -> "0 min"
            m < 1L -> "under 1 min"
            m < 60L -> "$m min"
            else -> "${m / 60L} h ${m % 60L} min"
        }
    }

    /** Mark every episode of a series as read, or put them all back to unread. Stats counters are untouched. */
    fun setSeriesRead(s: Series, v: Boolean) {
        val e = prefs.edit()
        for (p in s.episodes) {
            e.putBoolean("r:" + p.file.path, v)
            e.putInt("p:" + p.file.path, 0)
        }
        e.apply()
    }

    fun statsText(): String {
        val all = scan()
        val activeDays = days().size
        val finished = all.count { isRead(it.file) }
        val multi = all.groupBy { it.info.key }.values.filter { it.size > 1 }
        val seriesDone = multi.count { g -> g.all { isRead(it.file) } }
        val total = readingMsTotal()
        val avg = if (activeDays > 0) total / activeDays else 0L
        return "Time reading (estimate)\n" +
            "Today: ${fmtTime(readingMsToday())}\n" +
            "Total: ${fmtTime(total)}\n" +
            "Average per day: ${fmtTime(avg)}\n\n" +
            "PDFs in library: ${all.size}\n" +
            "Finished: $finished\n" +
            "Unread: ${all.size - finished}\n\n" +
            "Series with 2 or more parts: ${multi.size}\n" +
            "Series completed: $seriesDone\n\n" +
            "Times you reached the last page: ${prefs.getInt("finishes", 0)}\n" +
            "Pages finished: ${prefs.getInt("pages", 0)}\n\n" +
            "Current streak: ${streak()} days\n" +
            "Best streak: ${bestStreak()} days"
    }

    fun forget(f: File) {
        prefs.edit().remove("r:" + f.path).remove("p:" + f.path).apply()
    }

    fun isRead(f: File): Boolean = prefs.getBoolean("r:" + f.path, false)
    fun setRead(f: File, v: Boolean) = prefs.edit().putBoolean("r:" + f.path, v).apply()
    fun lastPage(f: File): Int = prefs.getInt("p:" + f.path, 0)
    fun setLastPage(f: File, p: Int) = prefs.edit().putInt("p:" + f.path, p).apply()
}

data class Thumb(val bitmap: Bitmap?, val pages: Int)

/** Renders page 1 of a PDF for the cover card, off the main thread. */
object Thumbs {
    private val exec = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val cache = LruCache<String, Thumb>(40)

    fun load(file: File, width: Int, done: (Thumb) -> Unit) {
        val key = file.path + ":" + file.lastModified()
        val hit = cache.get(key)
        if (hit != null) {
            done(hit)
            return
        }
        exec.execute {
            var bmp: Bitmap? = null
            var pages = 0
            try {
                val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                try {
                    val r = PdfRenderer(pfd)
                    try {
                        pages = r.pageCount
                        if (pages > 0) {
                            val p = r.openPage(0)
                            try {
                                val h = (width.toFloat() * p.height / p.width).toInt().coerceAtLeast(1)
                                val b = Bitmap.createBitmap(width, h, Bitmap.Config.ARGB_8888)
                                b.eraseColor(Color.WHITE)
                                p.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                bmp = b
                            } finally {
                                p.close()
                            }
                        }
                    } finally {
                        r.close()
                    }
                } finally {
                    pfd.close()
                }
            } catch (e: Exception) {
                // Unreadable or password protected: show a blank cover
            }
            val t = Thumb(bmp, pages)
            cache.put(key, t)
            main.post { done(t) }
        }
    }
}


/** Finds shelf cards that are probably the same book under slightly different names. Suggestions only. */
object Tidy {
    private val nonAlnum = Regex("[^\\p{L}\\p{N}]+")

    private fun norm(s: String) = s.lowercase().replace(nonAlnum, "")
    private fun words(s: String) = s.lowercase().split(nonAlnum).filter { it.length >= 3 }.toSet()
    private fun eps(s: Series) = s.episodes.mapNotNull { it.info.episode }.toSet()

    private fun lev(a: String, b: String): Int {
        val d = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = d[0]
            d[0] = i
            for (j in 1..b.length) {
                val t = d[j]
                d[j] = minOf(d[j] + 1, d[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1)
                prev = t
            }
        }
        return d[b.length]
    }

    fun similar(a: Series, b: Series): Boolean {
        // Two titles that both have the same episode number are different books
        val ea = eps(a)
        val eb = eps(b)
        if (ea.isNotEmpty() && eb.isNotEmpty() && ea.any { it in eb }) return false
        val na = norm(a.name)
        val nb = norm(b.name)
        if (na.isEmpty() || nb.isEmpty()) return false
        val short = if (na.length <= nb.length) na else nb
        val long = if (na.length <= nb.length) nb else na
        if (a.key.length >= 8 && b.key.isNotEmpty() && a.key[0] == b.key[0] && lev(a.key, b.key) <= 2) return true
        if (short.length >= 8 && long.startsWith(short)) return true
        var cp = 0
        while (cp < na.length && cp < nb.length && na[cp] == nb[cp]) cp++
        if (cp >= 14) return true
        val wa = words(a.name)
        val wb = words(b.name)
        val shared = wa.intersect(wb).size
        return shared >= 2 && shared.toFloat() / wa.union(wb).size >= 0.6f
    }

    fun suggestions(all: List<Series>): List<List<Series>> {
        val c = all.filter { it.group == null }
        val parent = IntArray(c.size) { it }
        fun find(x: Int): Int {
            var r = x
            while (parent[r] != r) r = parent[r]
            var y = x
            while (parent[y] != r) {
                val n = parent[y]
                parent[y] = r
                y = n
            }
            return r
        }
        for (i in c.indices) for (j in i + 1 until c.size) {
            if (similar(c[i], c[j])) parent[find(i)] = find(j)
        }
        return c.indices.groupBy { find(it) }.values
            .filter { it.size in 2..10 }
            .map { idx -> idx.map { c[it] }.sortedByDescending { it.episodes.size } }
            .sortedByDescending { g -> g.sumOf { it.episodes.size } }
    }
}
