package th.khabsabai

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.provider.Settings
import android.view.WindowManager
import android.webkit.*
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*

/** หน้าจอมือถือ = เว็บแอพขับสบายเดิม + สะพานเชื่อมกับแอพจริง (เสียง, ส่งจุดหมายไปจอรถ) */
class MainActivity : AppCompatActivity() {
    private lateinit var web: WebView
    private lateinit var voice: Voice
    private val scope = MainScope()
    private var geoCb: Pair<String, GeolocationPermissions.Callback>? = null
    private var locOn = false
    private val lm by lazy { getSystemService(Context.LOCATION_SERVICE) as LocationManager }
    private var lastGps = 0L

    /** ส่งตำแหน่งจาก GPS ของเครื่องให้แผนที่ในเว็บ */
    private val locL = LocationListener { l: Location ->
        if (l.provider == LocationManager.GPS_PROVIDER) lastGps = System.currentTimeMillis()
        else if (System.currentTimeMillis() - lastGps < 5000) return@LocationListener   // มี GPS แล้ว ไม่ใช้ค่าจากเน็ต
        val h = if (l.hasBearing()) l.bearing.toString() else "null"
        val sp = if (l.hasSpeed()) l.speed.toString() else "null"
        web.evaluateJavascript("window.khabPos&&khabPos(${l.longitude},${l.latitude},$h,$sp,${l.accuracy})", null)
    }
    @android.annotation.SuppressLint("MissingPermission")
    private fun startLoc() {
        if (locOn || !hasLoc()) return
        val gpsOn = try { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) } catch (_: Exception) { false }
        if (!gpsOn) web.postDelayed({ web.evaluateJavascript("window.khabGpsErr&&khabGpsErr('GPS ของมือถือปิดอยู่ ดึงแถบด้านบนลงมาแล้วเปิด \"ตำแหน่ง\"')", null) }, 2500)
        try { lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, locL, Looper.getMainLooper()); locOn = true } catch (_: Exception) {}
        try { lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 2000L, 0f, locL, Looper.getMainLooper()); locOn = true } catch (_: Exception) {}
        try {
            (lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) ?: lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER))?.let { l ->
                web.postDelayed({ web.evaluateJavascript("window.khabPos&&khabPos(${l.longitude},${l.latitude},null,0,${l.accuracy})", null) }, 1500)
            }
        } catch (_: Exception) {}
    }

    companion object { const val HOME = "https://kaewnapa.github.io/khab-sabai/" }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        voice = Voice(this)
        web = WebView(this)
        setContentView(web)
        web.settings.apply {
            javaScriptEnabled = true; domStorageEnabled = true; databaseEnabled = true
            setGeolocationEnabled(true); mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        web.addJavascriptInterface(Bridge(), "KhabNative")
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                val u = r.url
                if (u.host == "kaewnapa.github.io") return false
                try { startActivity(Intent(Intent.ACTION_VIEW, u)) } catch (_: Exception) {}
                return true
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onGeolocationPermissionsShowPrompt(origin: String, cb: GeolocationPermissions.Callback) {
                if (hasLoc()) cb.invoke(origin, true, true) else { geoCb = origin to cb; askLoc() }
            }
        }
        askLoc()
        if (!handleIntent(intent)) web.loadUrl(HOME)
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handleIntent(intent) }

    /** กลับมาที่แอพ (มีโฟกัสแล้วถึงอ่านคลิปบอร์ดได้) → ให้เว็บเช็กลิงก์ที่คัดลอกไว้ */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) web.postDelayed({ web.evaluateJavascript("window.checkClip&&checkClip()", null) }, 250)
    }

    /** รับจุดหมายจากแอพอื่น: geo:, google.navigation:, ลิงก์แชร์ */
    private fun handleIntent(i: Intent?): Boolean {
        if (i == null) return false
        val text = when (i.action) {
            Intent.ACTION_SEND -> listOfNotNull(i.getStringExtra(Intent.EXTRA_SUBJECT), i.getStringExtra(Intent.EXTRA_TEXT)).joinToString("\n")
            Intent.ACTION_VIEW -> i.data?.toString()
            else -> null
        } ?: return false
        if (text.isBlank()) return false
        Toast.makeText(this, "กำลังอ่านจุดหมาย…", Toast.LENGTH_SHORT).show()
        scope.launch {
            val d = withContext(Dispatchers.IO) {
                // geo:0,0?q=13.7,100.5(ชื่อ) หรือ geo:13.7,100.5
                val q = Regex("[?&]q=([^&]+)").find(text)?.groupValues?.get(1)?.let { Uri.decode(it) }
                Geo.parseAny(q ?: "") ?: Geo.parseAny(text)
            }
            val url = if (d != null) {
                NavState.pending.value = d
                HOME + "?to=" + Http.enc(String.format(java.util.Locale.US, "%.6f,%.6f", d.lat, d.lng)) +
                    (if (d.label.isNotEmpty()) "&title=" + Http.enc(d.label) else "")
            } else HOME + "?text=" + Http.enc(text)
            web.loadUrl(url)
        }
        return true
    }

    private fun hasLoc() = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    private fun askLoc() { if (!hasLoc()) ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 7) }
    override fun onRequestPermissionsResult(rc: Int, p: Array<out String>, g: IntArray) {
        super.onRequestPermissionsResult(rc, p, g)
        geoCb?.let { (o, cb) -> cb.invoke(o, hasLoc(), true) }; geoCb = null
        if (hasLoc()) startLoc() else {
            Toast.makeText(this, "ขับสบายต้องใช้ตำแหน่ง: กด สิทธิ์ → ตำแหน่ง → อนุญาตเสมอ/ขณะใช้แอป", Toast.LENGTH_LONG).show()
            try { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) } catch (_: Exception) {}
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { if (web.canGoBack()) web.goBack() else super.onBackPressed() }
    override fun onResume() { super.onResume(); startLoc() }
    override fun onDestroy() { try { lm.removeUpdates(locL) } catch (_: Exception) {}; voice.shutdown(); scope.cancel(); web.destroy(); super.onDestroy() }

    /** ฟังก์ชันที่เว็บแอพเรียกได้ผ่าน window.KhabNative */
    inner class Bridge {
        @JavascriptInterface fun speak(t: String) { if (!NavState.carActive) voice.say(t) }
        @JavascriptInterface fun speakForce(t: String) { voice.say(t, true) }
        @JavascriptInterface fun setVoice(ending: String, rate: Float, muted: Boolean) { voice.ending = ending; voice.rate = rate; voice.muted = muted }
        @JavascriptInterface fun carActive(): Boolean = NavState.carActive
        @JavascriptInterface fun setDest(lat: Double, lng: Double, label: String) { NavState.pending.value = Dest(lat, lng, label) }
        @JavascriptInterface fun readClipboard(): String {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            return cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString() ?: ""
        }
        @JavascriptInterface fun isApp(): Boolean = true
        @JavascriptInterface fun setPlaces(json: String) { Places.save(this@MainActivity, json) }
        /** เปิดลิงก์สั้น (maps.app.goo.gl ฯลฯ) จากในแอพโดยตรง แล้วส่งพิกัดกลับให้เว็บ */
        @JavascriptInterface fun resolveLink(text: String, cb: String) {
            if (!Regex("^[A-Za-z0-9_]+$").matches(cb)) return
            scope.launch {
                val d = withContext(Dispatchers.IO) { try { Geo.parseAny(text) } catch (e: Exception) { null } }
                val js = if (d != null) "window.$cb&&$cb(${d.lat},${d.lng},${org.json.JSONObject.quote(d.label)})" else "window.$cb&&$cb(null)"
                web.evaluateJavascript(js, null)
            }
        }
        @JavascriptInterface fun setTomTomKey(k: String) { TomTom.saveKey(this@MainActivity, k.ifEmpty { null }) }
    }
}
