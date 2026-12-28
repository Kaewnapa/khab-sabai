package th.khabsabai

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.*

/* ========== จุดหมายที่แชร์ระหว่างมือถือกับจอรถ ========== */
data class Dest(val lat: Double, val lng: Double, val label: String)

object NavState {
    /** จุดหมายล่าสุดที่ตั้งจากมือถือหรือจากแอพอื่น */
    val pending = MutableStateFlow<Dest?>(null)
    /** จอรถกำลังเชื่อมต่ออยู่ไหม (มือถือจะได้ไม่พูดซ้อน) */
    @Volatile var carActive = false
}

/* ========== สถานที่ที่บันทึกไว้ (ส่งมาจากเว็บแอพบนมือถือ) ========== */
data class Place(val type: String, val name: String, val lat: Double, val lng: Double)
object Places {
    fun save(ctx: Context, json: String) { ctx.applicationContext.getSharedPreferences("khab", Context.MODE_PRIVATE).edit().putString("places", json).apply() }
    fun all(ctx: Context): List<Place> = try {
        val a = org.json.JSONArray(ctx.applicationContext.getSharedPreferences("khab", Context.MODE_PRIVATE).getString("places", "[]"))
        (0 until a.length()).map { a.getJSONObject(it).let { o -> Place(o.optString("type"), o.optString("name"), o.getDouble("lat"), o.getDouble("lng")) } }
    } catch (e: Exception) { emptyList() }
    fun home(ctx: Context) = all(ctx).firstOrNull { it.type == "home" }
}

/* ========== เรขาคณิต ========== */
object Geo {
    private const val R = 6371000.0
    fun dist(a: DoubleArray, b: DoubleArray): Double {
        val dLa = Math.toRadians(b[1] - a[1]); val dLo = Math.toRadians(b[0] - a[0])
        val x = sin(dLa / 2).pow(2) + cos(Math.toRadians(a[1])) * cos(Math.toRadians(b[1])) * sin(dLo / 2).pow(2)
        return 2 * R * asin(sqrt(x))
    }
    fun brg(a: DoubleArray, b: DoubleArray): Double {
        val la1 = Math.toRadians(a[1]); val la2 = Math.toRadians(b[1]); val dl = Math.toRadians(b[0] - a[0])
        val y = sin(dl) * cos(la2); val x = cos(la1) * sin(la2) - sin(la1) * cos(la2) * cos(dl)
        return (Math.toDegrees(atan2(y, x)) + 360) % 360
    }
    /** จุดที่ใกล้ที่สุดบนเส้น a-b: [t, d, lng, lat] */
    fun proj(p: DoubleArray, a: DoubleArray, b: DoubleArray): DoubleArray {
        val k = cos(Math.toRadians(p[1]))
        val dx = (b[0] - a[0]) * k; val dy = b[1] - a[1]
        val l = dx * dx + dy * dy
        var t = if (l > 0) (((p[0] - a[0]) * k) * dx + (p[1] - a[1]) * dy) / l else 0.0
        t = t.coerceIn(0.0, 1.0)
        val pt = doubleArrayOf(a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t)
        return doubleArrayOf(t, dist(p, pt), pt[0], pt[1])
    }

    /* ---- อ่านพิกัดจากลิงก์ / ข้อความ ---- */
    private fun ok(a: Double, b: Double): Dest? {
        var la = a; var lo = b
        if (abs(la) > 90 && abs(lo) <= 90) { val t = la; la = lo; lo = t }
        return if (abs(la) <= 90 && abs(lo) <= 180 && !(la == 0.0 && lo == 0.0)) Dest(la, lo, "") else null
    }
    private val pats = listOf(
        Regex("!3d(-?\\d+\\.\\d+)!4d(-?\\d+\\.\\d+)"),
        Regex("[?&](?:q|ll|query|destination|daddr|to|sll)=(?:loc:)?(-?\\d+\\.\\d+)\\s*,\\s*(-?\\d+\\.\\d+)"),
        Regex("geo:(-?\\d+\\.\\d+),(-?\\d+\\.\\d+)"),
        Regex("center=(-?\\d+\\.\\d+)(?:,|%2C)(-?\\d+\\.\\d+)"),
        Regex("(?:^|[\\s(=:])(-?\\d{1,2}\\.\\d{3,})\\s*,\\s*(-?\\d{2,3}\\.\\d{3,})"),
        Regex("@(-?\\d+\\.\\d+),(-?\\d+\\.\\d+)")
    )
    fun coordsFrom(raw: String?): Dest? {
        if (raw.isNullOrBlank()) return null
        val dec = try { URLDecoder.decode(raw, "UTF-8") } catch (e: Exception) { raw }
        for (src in listOf(dec, raw)) for (rx in pats) {
            val m = rx.find(src) ?: continue
            val a = m.groupValues[1].toDoubleOrNull() ?: continue
            val b = m.groupValues[2].toDoubleOrNull() ?: continue
            ok(a, b)?.let { return it }
        }
        return null
    }
    fun geohash(h: String): Dest? {
        val base = "0123456789bcdefghjkmnpqrstuvwxyz"
        val la = doubleArrayOf(-90.0, 90.0); val lo = doubleArrayOf(-180.0, 180.0); var ev = true
        for (ch in h) {
            val v = base.indexOf(ch); if (v < 0) return null
            for (i in 4 downTo 0) {
                val bit = (v shr i) and 1; val r = if (ev) lo else la; val m = (r[0] + r[1]) / 2
                if (bit == 1) r[0] = m else r[1] = m; ev = !ev
            }
        }
        return Dest((la[0] + la[1]) / 2, (lo[0] + lo[1]) / 2, "")
    }
    /** เปิดลิงก์สั้นของ Google ตรงๆ (แอพจริงทำได้ ไม่ต้องผ่านตัวกลาง) */
    fun resolveShort(url: String): Dest? {
        var u = url; var hops = 0
        while (hops++ < 6) {
            val c = (URL(u).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false; connectTimeout = 8000; readTimeout = 8000
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) KhabSabai")
            }
            try {
                val code = c.responseCode
                val loc = c.getHeaderField("Location")
                if (code in 300..399 && loc != null) {
                    coordsFrom(loc)?.let { return it }
                    u = URL(URL(u), loc).toString(); continue
                }
                val body = c.inputStream.bufferedReader().use { it.readText() }
                coordsFrom(u)?.let { return it }
                coordsFrom(body)?.let { return it }
                // บางครั้งหน้ามือถือไม่มีพิกัด ลองขอแบบหน้าคอมพิวเตอร์อีกครั้ง
                val c2 = (URL(u).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000; readTimeout = 8000
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124 Safari/537.36")
                    setRequestProperty("Accept-Language", "th,en;q=0.8")
                }
                try {
                    val b2 = c2.inputStream.bufferedReader().use { it.readText() }
                    return coordsFrom(c2.url.toString()) ?: coordsFrom(b2)
                } finally { c2.disconnect() }
            } finally { c.disconnect() }
        }
        return null
    }
    /** แปลงข้อความ/ลิงก์ใดๆ เป็นจุดหมาย (เรียกนอก main thread) */
    fun parseAny(text: String): Dest? {
        coordsFrom(text)?.let { return it.copy(label = nameFrom(text)) }
        Regex("waze\\.com/ul/h([0-9a-z]+)", RegexOption.IGNORE_CASE).find(text)?.let { m ->
            geohash(m.groupValues[1])?.let { return it.copy(label = nameFrom(text)) }
        }
        Regex("https?://\\S+").find(text)?.let { m ->
            try { resolveShort(m.value)?.let { return it.copy(label = nameFrom(text)) } } catch (_: Exception) {}
        }
        return null
    }
    fun nameFrom(text: String): String =
        text.lines().map { it.replace(Regex("https?://\\S+"), "").trim() }
            .firstOrNull { it.isNotEmpty() && !Regex("^-?\\d+\\.\\d+\\s*,").containsMatchIn(it) } ?: ""
}

/* ========== เส้นทาง (OSRM ฟรี) ========== */
class Step(
    val type: String, val modifier: String, val exit: Int, val name: String, val ref: String,
    val destinations: String, val location: DoubleArray, val bearingBefore: Double, val bearingAfter: Double,
    val lanes: List<Pair<List<String>, Boolean>>, val classes: Set<String>, var startDist: Double = 0.0
)

class Route(val coords: List<DoubleArray>, val cum: DoubleArray, val steps: List<Step>, val duration: Double) {
    val total get() = cum.last()
    fun pointAt(d: Double): DoubleArray {
        if (d <= 0) return coords[0]; if (d >= total) return coords.last()
        var lo = 0; var hi = cum.size - 1
        while (hi - lo > 1) { val m = (lo + hi) / 2; if (cum[m] <= d) lo = m else hi = m }
        val seg = (cum[hi] - cum[lo]).takeIf { it > 0 } ?: 1.0; val t = (d - cum[lo]) / seg
        return doubleArrayOf(coords[lo][0] + (coords[hi][0] - coords[lo][0]) * t, coords[lo][1] + (coords[hi][1] - coords[lo][1]) * t)
    }
    private var lastIdx = 0
    class Snap(val along: Double, val pt: DoubleArray, val d: Double, val i: Int)
    fun snap(p: DoubleArray): Snap {
        var bd = 1e9; var bi = 0; var bt = 0.0; var bp = coords[0]
        fun scan(a: Int, b: Int) { for (i in a until b) { val r = Geo.proj(p, coords[i], coords[i + 1]); if (r[1] < bd) { bd = r[1]; bi = i; bt = r[0]; bp = doubleArrayOf(r[2], r[3]) } } }
        scan(max(0, lastIdx - 3), min(coords.size - 1, lastIdx + 400))
        if (bd > 60) scan(0, coords.size - 1)
        lastIdx = bi
        return Snap(cum[bi] + bt * (cum[min(bi + 1, cum.size - 1)] - cum[bi]), bp, bd, bi)
    }

    companion object {
        private const val OSRM = "https://router.project-osrm.org/route/v1/driving/"
        fun fetch(points: List<DoubleArray>, bearing: Double? = null): Route {
            val q = points.joinToString(";") { String.format(Locale.US, "%.6f,%.6f", it[0], it[1]) }
            var url = "$OSRM$q?overview=full&geometries=geojson&steps=true"
            if (points.size > 2) url += "&waypoints=0;${points.size - 1}"
            if (bearing != null && points.size == 2) url += "&bearings=${bearing.roundToInt()},60;"
            val js = JSONObject(Http.get(url))
            if (js.optString("code") != "Ok") throw Exception(js.optString("message", "no route"))
            return parse(js.getJSONArray("routes").getJSONObject(0))
        }
        fun parse(route: JSONObject): Route {
            val coords = ArrayList<DoubleArray>(); val steps = ArrayList<Step>(); val starts = ArrayList<Int>()
            val ja = route.getJSONArray("legs").getJSONObject(0).getJSONArray("steps")
            for (i in 0 until ja.length()) {
                val s = ja.getJSONObject(i)
                val g = s.getJSONObject("geometry").getJSONArray("coordinates")
                val start: Int
                if (coords.isEmpty()) { start = 0; for (k in 0 until g.length()) coords.add(pt(g, k)) }
                else { start = coords.size - 1; for (k in 1 until g.length()) coords.add(pt(g, k)) }
                starts.add(start)
                val m = s.getJSONObject("maneuver")
                val lanes = ArrayList<Pair<List<String>, Boolean>>(); val classes = HashSet<String>()
                s.optJSONArray("intersections")?.let { ints ->
                    for (k in 0 until ints.length()) {
                        val it0 = ints.getJSONObject(k)
                        it0.optJSONArray("classes")?.let { c -> for (z in 0 until c.length()) classes.add(c.getString(z)) }
                        if (k == 0) it0.optJSONArray("lanes")?.let { ls ->
                            for (z in 0 until ls.length()) {
                                val l = ls.getJSONObject(z); val ind = ArrayList<String>()
                                l.optJSONArray("indications")?.let { a -> for (w in 0 until a.length()) ind.add(a.getString(w)) }
                                lanes.add(ind to l.optBoolean("valid", false))
                            }
                        }
                    }
                }
                val loc = m.getJSONArray("location")
                steps.add(Step(
                    m.optString("type"), m.optString("modifier", "straight"), m.optInt("exit", 0),
                    s.optString("name"), s.optString("ref"), s.optString("destinations"),
                    doubleArrayOf(loc.getDouble(0), loc.getDouble(1)),
                    m.optDouble("bearing_before", 0.0), m.optDouble("bearing_after", 0.0), lanes, classes
                ))
            }
            val cum = DoubleArray(coords.size)
            for (i in 1 until coords.size) cum[i] = cum[i - 1] + Geo.dist(coords[i - 1], coords[i])
            steps.forEachIndexed { i, st -> st.startDist = cum[starts[i]] }
            return Route(coords, cum, steps, route.optDouble("duration", 0.0))
        }
        private fun pt(g: org.json.JSONArray, k: Int) = g.getJSONArray(k).let { doubleArrayOf(it.getDouble(0), it.getDouble(1)) }
    }
}

/* ========== ข้อความภาษาไทย ========== */
object Thai {
    private val MOD = mapOf("left" to "เลี้ยวซ้าย", "right" to "เลี้ยวขวา", "slight left" to "เบี่ยงซ้าย", "slight right" to "เบี่ยงขวา",
        "sharp left" to "เลี้ยวซ้ายหักศอก", "sharp right" to "เลี้ยวขวาหักศอก", "straight" to "ตรงไป", "uturn" to "กลับรถ")
    private fun side(m: String) = if (m.contains("left")) "ซ้าย" else if (m.contains("right")) "ขวา" else ""
    fun road(s: Step) = s.name.ifEmpty { s.ref }
    fun instr(s: Step): String {
        val m = s.modifier; val r = road(s)
        val txt = r + " " + s.destinations
        val toll = "toll" in s.classes
        val up = if (Regex("สะพาน|ยกระดับ").containsMatchIn(txt)) "ขึ้นสะพาน"
            else if (Regex("ทางด่วน|ทางพิเศษ|มอเตอร์เวย์").containsMatchIn(txt) || "motorway" in s.classes || toll) "ขึ้นทางด่วน" else ""
        var x = when (s.type) {
            "depart" -> return "ออกเดินทาง" + (if (r.isNotEmpty()) " ไปตาม$r" else "")
            "arrive" -> return "ถึงจุดหมาย" + (if (side(m).isNotEmpty()) " อยู่ทาง" + side(m) else "")
            "roundabout", "rotary" -> "เข้าวงเวียน ออกทางที่ ${max(1, s.exit)}"
            "roundabout turn" -> "ที่วงเวียน " + (MOD[m] ?: "ตรงไป")
            "exit roundabout", "exit rotary" -> "ออกจากวงเวียน"
            "fork" -> if (m == "straight") "ทางแยก ตรงไป" else "ทางแยก ชิด" + side(m)
            "merge" -> "รวมเลน" + (if (side(m).isNotEmpty()) " ชิด" + side(m) else "")
            "on ramp" -> up.ifEmpty { "เข้าทางขึ้น" } + (if (side(m).isNotEmpty()) "ด้าน" + side(m) else "") + (if (toll) " (มีค่าผ่านทาง)" else "")
            "off ramp" -> "ออกทางลง" + (if (side(m).isNotEmpty()) "ด้าน" + side(m) else "")
            "end of road" -> "สุดทาง " + (MOD[m] ?: "")
            "continue" -> if (m == "straight") "ตรงไป" else MOD[m] ?: "ไปต่อ"
            "new name" -> "ตรงไป"
            else -> MOD[m] ?: "ไปต่อ"
        }
        if (s.destinations.isNotEmpty()) x += " ไป " + s.destinations else if (r.isNotEmpty()) x += " เข้าสู่ $r"
        return x
    }
    fun fmtD(d: Double) = if (d < 1000) "${max(10, (d / 10).roundToInt() * 10)} ม." else String.format(Locale.US, if (d < 10000) "%.1f กม." else "%.0f กม.", d / 1000)
    fun sayD(d: Double) = if (d < 1000) "${(d / 50).roundToInt() * 50} เมตร" else String.format(Locale.US, "%.1f กิโลเมตร", d / 1000)
}

/* ========== HTTP ง่ายๆ ========== */
object Http {
    fun get(url: String): String {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10000; readTimeout = 15000
            setRequestProperty("User-Agent", "KhabSabai/1.0 (personal navigation app)")
        }
        try { return c.inputStream.bufferedReader().use { it.readText() } } finally { c.disconnect() }
    }
    fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
    fun post(url: String, json: String): String {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10000; readTimeout = 15000; requestMethod = "POST"; doOutput = true
            setRequestProperty("Content-Type", "application/json")
        }
        try {
            c.outputStream.use { it.write(json.toByteArray()) }
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally { c.disconnect() }
    }
}

/* ========== TomTom: เส้นทางนับรถติด (ใช้คีย์เดียวกับปุ่ม "จร" บนมือถือ) ========== */
object TomTom {
    class Res(val sec: Double, val delay: Double, val length: Double, val points: List<DoubleArray>)
    fun key(ctx: Context): String? = ctx.applicationContext.getSharedPreferences("khab", Context.MODE_PRIVATE)
        .getString("ttKey", null)?.takeIf { it.length >= 20 }
    fun saveKey(ctx: Context, k: String?) {
        ctx.applicationContext.getSharedPreferences("khab", Context.MODE_PRIVATE).edit().putString("ttKey", k?.takeIf { it.length >= 20 }).apply()
    }
    /** support = จุดตามเส้นทางเดิม (คำนวณเวลารวมรถติดของเส้นนั้น) หรือ null = หาเส้นที่เร็วที่สุดตอนนี้ */
    fun route(key: String, from: DoubleArray, to: DoubleArray, support: List<DoubleArray>?): Res {
        val loc = String.format(Locale.US, "%.6f,%.6f:%.6f,%.6f", from[1], from[0], to[1], to[0])
        // ใช้ระบบ Orbis (คีย์ใหม่) ก่อน ถ้าไม่ได้ค่อยลองระบบเดิม
        val urls = listOf(
            "https://api.tomtom.com/maps/orbis/routing/calculateRoute/$loc/json?apiVersion=2&key=" + Http.enc(key) + "&traffic=live&travelMode=car&routeType=fast",
            "https://api.tomtom.com/routing/1/calculateRoute/$loc/json?key=" + Http.enc(key) + "&traffic=true&travelMode=car&routeType=fastest&computeTravelTimeFor=all")
        val payload = support?.let {
            val arr = org.json.JSONArray()
            it.forEach { p -> arr.put(JSONObject().put("latitude", p[1]).put("longitude", p[0])) }
            JSONObject().put("supportingPoints", arr).toString()
        }
        var body: String? = null; var err: Exception? = null
        for (u in urls) {
            try { body = if (payload != null) Http.post(u, payload) else Http.get(u); break } catch (e: Exception) { err = e }
        }
        val r = JSONObject(body ?: throw (err ?: Exception("tt"))).getJSONArray("routes").getJSONObject(0)
        val sm = r.getJSONObject("summary")
        val ps = r.getJSONArray("legs").getJSONObject(0).getJSONArray("points")
        val pts = (0 until ps.length()).map { ps.getJSONObject(it).let { o -> doubleArrayOf(o.getDouble("longitude"), o.getDouble("latitude")) } }
        return Res(sm.optDouble("travelTimeInSeconds"), sm.optDouble("trafficDelayInSeconds", 0.0), sm.optDouble("lengthInMeters"), pts)
    }
}

/* ========== เสียงพูดภาษาไทย (ออกลำโพงรถผ่านช่องเสียงนำทาง) ========== */
class Voice(ctx: Context) : TextToSpeech.OnInitListener {
    private val app = ctx.applicationContext
    private val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val attrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(attrs).build()
    private var tts: TextToSpeech? = TextToSpeech(app, this)
    private var ready = false
    private val prefs = app.getSharedPreferences("khab", Context.MODE_PRIVATE)
    var muted: Boolean
        get() = prefs.getBoolean("muted", false)
        set(v) { prefs.edit().putBoolean("muted", v).apply(); if (v) tts?.stop() }
    var ending: String
        get() = prefs.getString("ending", "ค่ะ") ?: "ค่ะ"
        set(v) { prefs.edit().putString("ending", v).apply() }
    var rate: Float
        get() = prefs.getFloat("rate", 0.95f)
        set(v) { prefs.edit().putFloat("rate", v).apply(); tts?.setSpeechRate(v) }

    override fun onInit(status: Int) {
        val t = tts ?: return
        if (status != TextToSpeech.SUCCESS) return
        t.language = Locale("th", "TH")
        t.setAudioAttributes(attrs)
        t.setSpeechRate(rate); t.setPitch(1.0f)
        // เลือกเสียงไทยคุณภาพสูงสุดที่มีในเครื่อง
        try {
            t.voices?.filter { it.locale.language == "th" && !it.isNetworkConnectionRequired }
                ?.maxByOrNull { it.quality }?.let { t.voice = it }
        } catch (_: Exception) {}
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { am.abandonAudioFocusRequest(focus) }
            @Deprecated("deprecated") override fun onError(id: String?) { am.abandonAudioFocusRequest(focus) }
        })
        ready = true
    }
    fun say(text: String, force: Boolean = false) {
        if ((muted && !force) || !ready) return
        var t = text.replace(Regex("\\s+"), " ").trim()
        if (ending.isNotEmpty() && !Regex("(ค่ะ|ครับ|คะ|นะ)$").containsMatchIn(t)) t += " $ending"
        am.requestAudioFocus(focus)
        tts?.speak(t, TextToSpeech.QUEUE_FLUSH, Bundle(), "k" + System.nanoTime())
    }
    fun shutdown() { tts?.stop(); tts?.shutdown(); tts = null }
}
