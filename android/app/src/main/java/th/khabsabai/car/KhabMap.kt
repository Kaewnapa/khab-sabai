package th.khabsabai.car

import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.car.app.CarContext
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.*
import org.maplibre.android.style.layers.PropertyFactory.*
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.android.style.sources.RasterSource
import org.maplibre.android.style.sources.TileSet
import org.maplibre.android.style.sources.VectorSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point

/**
 * แผนที่ 3D บนจอรถ: วาด MapLibre ลงจอเสมือน (VirtualDisplay) ที่ผูกกับพื้นผิวที่ Android Auto ให้มา
 * + แผงภาพ 3D ทางแยกข้างหน้า (แผนที่เล็กมุมจอ) + ชั้นสีจราจร TomTom
 */
class KhabMap(private val car: CarContext) : SurfaceCallback {
    private var vd: VirtualDisplay? = null
    private var pres: Presentation? = null
    private var mapView: MapView? = null
    private var jvView: MapView? = null
    private var jvBox: FrameLayout? = null
    private var jvLabel: TextView? = null
    var map: MapLibreMap? = null; private set
    private var jvMap: MapLibreMap? = null
    private var style: Style? = null
    private var jvStyle: Style? = null
    private var visible = Rect()
    private var w = 0; private var h = 0
    var onReady: (() -> Unit)? = null
    var onUserMove: (() -> Unit)? = null
    var dark = true
    private var trafficKey: String? = null
    private var trafficStamp = 0L

    // ข้อมูลล่าสุด เผื่อสไตล์โหลดใหม่
    private var lastRoute: List<DoubleArray>? = null
    private var lastTurn: List<DoubleArray>? = null
    private var lastTurnB = 0.0

    companion object {
        const val DARK = "https://tiles.openfreemap.org/styles/dark"
        const val LIGHT = "https://tiles.openfreemap.org/styles/liberty"
    }

    override fun onSurfaceAvailable(sc: SurfaceContainer) {
        val surface = sc.surface ?: return
        w = sc.width; h = sc.height
        MapLibre.getInstance(car.applicationContext)
        val dm = car.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        vd = dm.createVirtualDisplay("KhabSabaiMap", sc.width, sc.height, sc.dpi, surface,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY)
        val display = vd!!.display
        val dctx = car.createDisplayContext(display)

        val root = FrameLayout(dctx)
        val mv = MapView(dctx); mapView = mv
        root.addView(mv, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        // แผงภาพ 3D ทางแยก: กรอบสีฟ้า + แผนที่เล็ก + ป้ายระยะ
        val box = FrameLayout(dctx).apply { setBackgroundColor(Color.rgb(34, 211, 238)); setPadding(4, 4, 4, 4); visibility = View.INVISIBLE }
        val jv = MapView(dctx); jvView = jv
        box.addView(jv, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        val lbl = TextView(dctx).apply {
            setTextColor(Color.WHITE); textSize = 20f; setPadding(16, 6, 16, 6)
            setBackgroundColor(Color.argb(220, 37, 99, 235)); paint.isFakeBoldText = true
        }
        jvLabel = lbl
        box.addView(lbl, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
        root.addView(box, FrameLayout.LayoutParams((w * 0.36).toInt(), (h * 0.46).toInt(), Gravity.TOP or Gravity.END))
        jvBox = box

        pres = Presentation(dctx, display).apply { setContentView(root); show() }
        mv.onCreate(null); mv.onStart(); mv.onResume()
        jv.onCreate(null); jv.onStart(); jv.onResume()
        mv.getMapAsync { m ->
            map = m
            m.uiSettings.apply { isAttributionEnabled = false; isLogoEnabled = false; isCompassEnabled = false }
            loadStyle(if (dark) DARK else LIGHT)
        }
        jv.getMapAsync { m ->
            jvMap = m
            m.uiSettings.apply { isAttributionEnabled = false; isLogoEnabled = false; isCompassEnabled = false; setAllGesturesEnabled(false) }
            m.setStyle(Style.Builder().fromUri(if (dark) DARK else LIGHT)) { st -> jvStyle = st; addLayers(st, true); pushData(st) }
        }
    }

    fun loadStyle(url: String) {
        val m = map ?: return
        m.setStyle(Style.Builder().fromUri(url)) { st ->
            style = st
            addLayers(st, false)
            pushData(st)
            trafficKey?.let { addTraffic(st, it) }
            onReady?.invoke()
        }
    }

    private fun addLayers(st: Style, inset: Boolean) {
        val dk = dark
        // ตึก 3D (สูงยิ่งสว่าง)
        val vsrc = st.sources.firstOrNull { it is VectorSource }?.id
        if (vsrc != null && st.layers.none { it is FillExtrusionLayer }) {
            val firstSym = st.layers.firstOrNull { it is SymbolLayer }?.id
            val hgt = Expression.coalesce(Expression.get("render_height"), Expression.literal(8))
            val b = FillExtrusionLayer("b3d", vsrc).withSourceLayer("building").withProperties(
                fillExtrusionColor(if (dk) Expression.interpolate(Expression.linear(), hgt,
                    Expression.stop(0, Expression.color(Color.rgb(26, 35, 53))), Expression.stop(60, Expression.color(Color.rgb(58, 74, 104))))
                    else Expression.color(Color.rgb(214, 208, 196))),
                fillExtrusionHeight(hgt),
                fillExtrusionBase(Expression.coalesce(Expression.get("render_min_height"), Expression.literal(0))),
                fillExtrusionOpacity(0.88f))
            b.minZoom = 14f
            if (firstSym != null) st.addLayerBelow(b, firstSym) else st.addLayer(b)
        }
        // เงาใต้สะพาน ให้ดูลอยขึ้น
        if (vsrc != null) try {
            val firstBridge = st.layers.firstOrNull { it.id.contains("bridge") }?.id
            if (firstBridge != null) {
                val sh = LineLayer("brShadow", vsrc).withSourceLayer("transportation").withProperties(
                    lineColor(if (dk) "rgba(0,0,0,0.6)" else "rgba(15,23,42,0.38)"), lineJoin(Property.LINE_JOIN_ROUND),
                    lineBlur(Expression.interpolate(Expression.linear(), Expression.zoom(), Expression.stop(13, 2), Expression.stop(18, 10))),
                    lineWidth(Expression.interpolate(Expression.linear(), Expression.zoom(), Expression.stop(13, 3), Expression.stop(18, 34))),
                    lineTranslate(arrayOf(0f, 9f)), lineTranslateAnchor(Property.LINE_TRANSLATE_ANCHOR_VIEWPORT))
                sh.setFilter(Expression.eq(Expression.get("brunnel"), Expression.literal("bridge")))
                sh.minZoom = 13f
                st.addLayerBelow(sh, firstBridge)
            }
        } catch (_: Exception) {}

        st.addSource(GeoJsonSource("route"))
        st.addSource(GeoJsonSource("turn"))
        st.addSource(GeoJsonSource("turnHead"))
        st.addSource(GeoJsonSource("me"))
        st.addImage("puck", Icons.puck())
        st.addImage("thead", Icons.arrowHead())
        val round = arrayOf(lineJoin(Property.LINE_JOIN_ROUND), lineCap(Property.LINE_CAP_ROUND))
        st.addLayer(LineLayer("rGlow", "route").withProperties(*round, lineColor("#22d3ee"), lineOpacity(if (dk) 0.45f else 0.3f),
            lineBlur(Expression.interpolate(Expression.linear(), Expression.zoom(), Expression.stop(12, 4), Expression.stop(18, 16))),
            lineWidth(Expression.interpolate(Expression.linear(), Expression.zoom(), Expression.stop(12, 12), Expression.stop(18, 48)))))
        st.addLayer(LineLayer("rCase", "route").withProperties(*round, lineColor(if (dk) "#0e7490" else "#0b2f6b"),
            lineWidth(Expression.interpolate(Expression.linear(), Expression.zoom(), Expression.stop(12, 6), Expression.stop(18, 26)))))
        st.addLayer(LineLayer("rLine", "route").withProperties(*round, lineColor(if (dk) "#5eead4" else "#2f7bff"),
            lineWidth(Expression.interpolate(Expression.linear(), Expression.zoom(), Expression.stop(12, 3.5), Expression.stop(18, 18)))))
        st.addLayer(LineLayer("tCase", "turn").withProperties(*round, lineColor("#0b2f6b"),
            lineWidth(Expression.interpolate(Expression.linear(), Expression.zoom(), Expression.stop(14, 7), Expression.stop(19, 32)))))
        st.addLayer(LineLayer("tLine", "turn").withProperties(*round, lineColor("#ffffff"),
            lineWidth(Expression.interpolate(Expression.linear(), Expression.zoom(), Expression.stop(14, 4), Expression.stop(19, 21)))))
        st.addLayer(SymbolLayer("tHead", "turnHead").withProperties(iconImage("thead"), iconAnchor(Property.ICON_ANCHOR_BOTTOM),
            iconRotate(Expression.get("b")), iconRotationAlignment(Property.ICON_ROTATION_ALIGNMENT_MAP), iconPitchAlignment(Property.ICON_PITCH_ALIGNMENT_MAP),
            iconAllowOverlap(true), iconIgnorePlacement(true),
            iconSize(Expression.interpolate(Expression.linear(), Expression.zoom(), Expression.stop(14, 0.3), Expression.stop(19, 1.5)))))
        st.addLayer(SymbolLayer("meL", "me").withProperties(iconImage("puck"), iconRotate(Expression.get("b")),
            iconRotationAlignment(Property.ICON_ROTATION_ALIGNMENT_MAP), iconPitchAlignment(Property.ICON_PITCH_ALIGNMENT_MAP),
            iconAllowOverlap(true), iconIgnorePlacement(true), iconSize(if (inset) 0.6f else 0.8f)))
    }

    private fun pushData(st: Style) {
        setRouteOn(st, lastRoute); setTurnOn(st, lastTurn, lastTurnB)
    }

    private fun pts(c: List<DoubleArray>) = c.map { Point.fromLngLat(it[0], it[1]) }
    private val empty get() = FeatureCollection.fromFeatures(emptyList<Feature>())

    private fun setRouteOn(st: Style?, c: List<DoubleArray>?) {
        val s = st?.getSourceAs<GeoJsonSource>("route") ?: return
        if (c == null || c.size < 2) s.setGeoJson(empty) else s.setGeoJson(LineString.fromLngLats(pts(c)))
    }
    private fun setTurnOn(st: Style?, c: List<DoubleArray>?, b: Double) {
        val t = st?.getSourceAs<GeoJsonSource>("turn") ?: return
        val hd = st.getSourceAs<GeoJsonSource>("turnHead") ?: return
        if (c == null || c.size < 2) { t.setGeoJson(empty); hd.setGeoJson(empty); return }
        t.setGeoJson(LineString.fromLngLats(pts(c)))
        val f = Feature.fromGeometry(Point.fromLngLat(c.last()[0], c.last()[1])); f.addNumberProperty("b", b)
        hd.setGeoJson(f)
    }
    fun setRoute(c: List<DoubleArray>?) { lastRoute = c; setRouteOn(style, c); setRouteOn(jvStyle, c) }
    fun setTurn(c: List<DoubleArray>?, b: Double) { lastTurn = c; lastTurnB = b; setTurnOn(style, c, b); setTurnOn(jvStyle, c, b) }
    fun setMe(p: DoubleArray, bearing: Double) {
        for (st in listOf(style, jvStyle)) {
            val s = st?.getSourceAs<GeoJsonSource>("me") ?: continue
            val f = Feature.fromGeometry(Point.fromLngLat(p[0], p[1])); f.addNumberProperty("b", bearing)
            s.setGeoJson(f)
        }
    }

    /* ---------- แผงภาพ 3D ทางแยก ---------- */
    private var jvShown = false
    private var jvKey = ""
    fun showJunction(loc: DoubleArray, approachBearing: Double, label: String) {
        val box = jvBox ?: return; val m = jvMap ?: return
        val key = String.format(java.util.Locale.US, "%.5f,%.5f", loc[0], loc[1])
        jvLabel?.text = label
        if (!jvShown || key != jvKey) {
            jvKey = key
            // วางแผงไว้มุมขวาบนของพื้นที่ที่มองเห็น (ไม่ทับป้ายบอกทาง)
            val area = if (visible.width() > 0) visible else Rect(0, 0, w, h)
            (box.layoutParams as FrameLayout.LayoutParams).apply {
                width = (area.width() * 0.42).toInt().coerceAtLeast(200); height = (area.height() * 0.5).toInt().coerceAtLeast(160)
                topMargin = area.top + 12; rightMargin = (w - area.right) + 12
                box.layoutParams = this
            }
            m.moveCamera(CameraUpdateFactory.newCameraPosition(
                CameraPosition.Builder().target(LatLng(loc[1], loc[0])).zoom(18.3).bearing(approachBearing).tilt(70.0).padding(0.0, 120.0, 0.0, 0.0).build()))
        }
        if (!jvShown) { jvShown = true; box.visibility = View.VISIBLE }
    }
    fun hideJunction() { if (jvShown) { jvShown = false; jvBox?.visibility = View.INVISIBLE } }

    /* ---------- ชั้นสีจราจร TomTom ---------- */
    fun setTraffic(key: String?) {
        trafficKey = key?.takeIf { it.length >= 20 }
        val st = style ?: return
        removeTraffic(st)
        trafficKey?.let { addTraffic(st, it) }
    }
    /** โหลดสีจราจรใหม่ (เรียกทุก 2 นาที) */
    fun refreshTraffic() { val st = style ?: return; val k = trafficKey ?: return; removeTraffic(st); addTraffic(st, k) }
    private fun removeTraffic(st: Style) {
        try { st.removeLayer("traffic") } catch (_: Exception) {}
        try { st.removeSource("traffic") } catch (_: Exception) {}
    }
    private fun addTraffic(st: Style, key: String) {
        try {
            trafficStamp = System.currentTimeMillis() / 120000
            val url = "https://api.tomtom.com/maps/orbis/traffic/tile/flow/{z}/{x}/{y}.png?apiVersion=1&style=light&tileSize=256&key=$key&t=$trafficStamp"
            val ts = TileSet("2.1.0", url).apply { maxZoom = 16f; minZoom = 0f }
            st.addSource(RasterSource("traffic", ts, 256))
            val lyr = RasterLayer("traffic", "traffic").withProperties(rasterOpacity(0.9f))
            if (st.getLayer("rGlow") != null) st.addLayerBelow(lyr, "rGlow") else st.addLayer(lyr)
        } catch (_: Exception) {}
    }

    /* ---------- กล้อง ---------- */
    /** กล้องตามรถ: รถอยู่ค่อนลงล่างของพื้นที่ที่มองเห็น */
    fun follow(p: DoubleArray, bearing: Double, zoom: Double, tilt: Double, ms: Int) {
        val m = map ?: return
        val area = if (visible.width() > 0) visible else Rect(0, 0, w, h)
        val top = area.top + area.height() * 0.45
        val cam = CameraPosition.Builder().target(LatLng(p[1], p[0])).zoom(zoom).bearing(bearing).tilt(tilt)
            .padding(area.left.toDouble(), top, (w - area.right).toDouble(), (h - area.bottom).toDouble()).build()
        m.easeCamera(CameraUpdateFactory.newCameraPosition(cam), ms)
    }

    override fun onVisibleAreaChanged(r: Rect) { visible = Rect(r) }
    override fun onStableAreaChanged(r: Rect) {}
    override fun onScroll(dx: Float, dy: Float) { map?.scrollBy(-dx, -dy, 0); onUserMove?.invoke() }
    override fun onScale(fx: Float, fy: Float, s: Float) {
        val m = map ?: return
        val z = m.cameraPosition.zoom + if (s < 0) 1.0 else (Math.log(s.toDouble()) / Math.log(2.0))
        m.easeCamera(CameraUpdateFactory.zoomTo(z.coerceIn(3.0, 20.0)), 200); onUserMove?.invoke()
    }

    override fun onSurfaceDestroyed(sc: SurfaceContainer) { release() }
    fun release() {
        for (v in listOf(mapView, jvView)) v?.let { try { it.onPause(); it.onStop(); it.onDestroy() } catch (_: Exception) {} }
        mapView = null; jvView = null; map = null; jvMap = null; style = null; jvStyle = null; jvBox = null; jvShown = false
        try { pres?.dismiss() } catch (_: Exception) {}
        pres = null; vd?.release(); vd = null
    }
}
