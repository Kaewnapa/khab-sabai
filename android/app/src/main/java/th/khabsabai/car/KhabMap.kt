package th.khabsabai.car

import android.app.Presentation
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.content.Context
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
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point

/**
 * แผนที่ 3D บนจอรถ: วาด MapLibre ลงจอเสมือน (VirtualDisplay) ที่ผูกกับพื้นผิวที่ Android Auto ให้มา
 */
class KhabMap(private val car: CarContext) : SurfaceCallback {
    private var vd: VirtualDisplay? = null
    private var pres: Presentation? = null
    private var mapView: MapView? = null
    var map: MapLibreMap? = null; private set
    private var style: Style? = null
    private var visible = Rect()
    private var w = 0; private var h = 0
    var onReady: (() -> Unit)? = null
    var dark = true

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
        val mv = MapView(dctx)
        mapView = mv
        pres = Presentation(dctx, display).apply { setContentView(mv); show() }
        mv.onCreate(null); mv.onStart(); mv.onResume()
        mv.getMapAsync { m ->
            map = m
            m.uiSettings.apply { isAttributionEnabled = false; isLogoEnabled = false; isCompassEnabled = false }
            loadStyle(if (dark) DARK else LIGHT)
        }
    }

    fun loadStyle(url: String) {
        val m = map ?: return
        m.setStyle(Style.Builder().fromUri(url)) { st ->
            style = st
            addLayers(st)
            onReady?.invoke()
        }
    }

    private fun addLayers(st: Style) {
        val dk = dark
        // ตึก 3D
        val vsrc = st.sources.firstOrNull { it.javaClass.simpleName == "VectorSource" }?.id
        if (vsrc != null && st.layers.none { it is FillExtrusionLayer }) {
            val firstSym = st.layers.firstOrNull { it is SymbolLayer }?.id
            val b = FillExtrusionLayer("b3d", vsrc).withSourceLayer("building").withProperties(
                fillExtrusionColor(if (dk) Expression.interpolate(Expression.linear(), Expression.coalesce(Expression.get("render_height"), Expression.literal(8)),
                    Expression.stop(0, Expression.color(android.graphics.Color.rgb(26, 35, 53))), Expression.stop(60, Expression.color(android.graphics.Color.rgb(58, 74, 104))))
                    else Expression.color(android.graphics.Color.rgb(214, 208, 196))),
                fillExtrusionHeight(Expression.coalesce(Expression.get("render_height"), Expression.literal(8))),
                fillExtrusionBase(Expression.coalesce(Expression.get("render_min_height"), Expression.literal(0))),
                fillExtrusionOpacity(0.88f))
            b.minZoom = 14f
            if (firstSym != null) st.addLayerBelow(b, firstSym) else st.addLayer(b)
        }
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
            iconAllowOverlap(true), iconIgnorePlacement(true), iconSize(0.8f)))
    }

    private fun pts(c: List<DoubleArray>) = c.map { Point.fromLngLat(it[0], it[1]) }
    fun setRoute(c: List<DoubleArray>?) {
        val s = style?.getSourceAs<GeoJsonSource>("route") ?: return
        if (c == null || c.size < 2) s.setGeoJson(FeatureCollection.fromFeatures(emptyList<Feature>())) else s.setGeoJson(LineString.fromLngLats(pts(c)))
    }
    fun setTurn(c: List<DoubleArray>?, headBearing: Double) {
        val t = style?.getSourceAs<GeoJsonSource>("turn") ?: return
        val hd = style?.getSourceAs<GeoJsonSource>("turnHead") ?: return
        if (c == null || c.size < 2) {
            t.setGeoJson(FeatureCollection.fromFeatures(emptyList<Feature>())); hd.setGeoJson(FeatureCollection.fromFeatures(emptyList<Feature>())); return
        }
        t.setGeoJson(LineString.fromLngLats(pts(c)))
        val f = Feature.fromGeometry(Point.fromLngLat(c.last()[0], c.last()[1])); f.addNumberProperty("b", headBearing)
        hd.setGeoJson(f)
    }
    fun setMe(p: DoubleArray, bearing: Double) {
        val s = style?.getSourceAs<GeoJsonSource>("me") ?: return
        val f = Feature.fromGeometry(Point.fromLngLat(p[0], p[1])); f.addNumberProperty("b", bearing)
        s.setGeoJson(f)
    }

    /** กล้องตามรถ: รถอยู่ค่อนลงล่างของพื้นที่ที่มองเห็น */
    fun follow(p: DoubleArray, bearing: Double, zoom: Double, tilt: Double, ms: Int) {
        val m = map ?: return
        val area = if (visible.width() > 0) visible else Rect(0, 0, w, h)
        val top = area.top + area.height() * 0.45
        val cam = CameraPosition.Builder().target(LatLng(p[1], p[0])).zoom(zoom).bearing(bearing).tilt(tilt)
            .padding(area.left.toDouble(), top, (w - area.right).toDouble(), (h - area.bottom).toDouble()).build()
        m.easeCamera(CameraUpdateFactory.newCameraPosition(cam), ms)
    }
    fun overview(c: List<DoubleArray>) {
        val m = map ?: return
        if (c.size < 2) return
        val b = org.maplibre.android.geometry.LatLngBounds.Builder()
        c.forEach { b.include(LatLng(it[1], it[0])) }
        val area = if (visible.width() > 0) visible else Rect(0, 0, w, h)
        m.easeCamera(CameraUpdateFactory.newLatLngBounds(b.build(), area.left + 40, area.top + 40, w - area.right + 40, h - area.bottom + 40), 800)
    }

    override fun onVisibleAreaChanged(r: Rect) { visible = Rect(r) }
    override fun onStableAreaChanged(r: Rect) {}
    override fun onScroll(dx: Float, dy: Float) { map?.scrollBy(-dx, -dy, 0) ; onUserMove?.invoke() }
    override fun onScale(fx: Float, fy: Float, s: Float) {
        val m = map ?: return
        val z = m.cameraPosition.zoom + if (s < 0) 1.0 else (Math.log(s.toDouble()) / Math.log(2.0))
        m.easeCamera(CameraUpdateFactory.zoomTo(z.coerceIn(3.0, 20.0)), 200); onUserMove?.invoke()
    }
    var onUserMove: (() -> Unit)? = null

    override fun onSurfaceDestroyed(sc: SurfaceContainer) { release() }
    fun release() {
        mapView?.let { try { it.onPause(); it.onStop(); it.onDestroy() } catch (_: Exception) {} }
        mapView = null; map = null; style = null
        try { pres?.dismiss() } catch (_: Exception) {}
        pres = null; vd?.release(); vd = null
    }
}
