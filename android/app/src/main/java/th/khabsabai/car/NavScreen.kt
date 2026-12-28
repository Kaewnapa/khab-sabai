package th.khabsabai.car

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.*
import androidx.car.app.navigation.NavigationManager
import androidx.car.app.navigation.NavigationManagerCallback
import androidx.car.app.navigation.model.*
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import th.khabsabai.Dest
import th.khabsabai.Geo
import th.khabsabai.NavState
import th.khabsabai.Route
import th.khabsabai.Thai
import th.khabsabai.TomTom
import th.khabsabai.Voice
import th.khabsabai.Step as RStep
import java.util.TimeZone
import kotlin.math.*

/** หน้าหลักบนจอรถ: แผนที่ 3D + ป้ายบอกทาง + เสียงนำทาง */
class NavScreen(car: CarContext) : Screen(car), DefaultLifecycleObserver {
    private val scope = MainScope()
    private val map = KhabMap(car)
    private val voice = Voice(car)
    private val navMgr = car.getCarService(NavigationManager::class.java)
    private val lm = car.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    private var dest: Dest? = null
    private var rt: Route? = null
    private var nav = false
    private var loading = false
    private var me: DoubleArray? = null
    private var meHead = 0.0
    private var meSpeed = 0.0
    private var follow = true
    private var tilt3D = true
    private var simJob: Job? = null
    private var spoken = HashMap<Int, MutableSet<String>>()
    private var lastStep = -1
    private var offCount = 0
    private var lastReroute = 0L
    private var turnN = -1
    private var arrived = false
    // ระบบรถติด (TomTom)
    private var ttKey: String? = null
    private var ttBusy = false
    private var lastTT = 0L
    private var slowSince = 0L
    private var tEtaSec = -1.0; private var tEtaDelay = 0.0; private var tEtaAlong = 0.0
    private var oldRoute: Route? = null
    private var undoUntil = 0L

    // ค่าที่ใช้วาดป้ายบอกทาง
    private var gStep: RStep? = null
    private var gAfter: RStep? = null
    private var gDist = 0.0
    private var gRemain = 0.0
    private var gSec = 0.0

    init {
        lifecycle.addObserver(this)
        car.getCarService(AppManager::class.java).setSurfaceCallback(map)
        ttKey = TomTom.key(car)
        map.onReady = { map.setTraffic(ttKey); rt?.let { map.setRoute(it.coords) }; me?.let { map.setMe(it, meHead); if (!nav) map.follow(it, 0.0, 15.5, 0.0, 600) } }
        map.onUserMove = { if (nav) { follow = false; invalidate() } }
        navMgr.setNavigationManagerCallback(object : NavigationManagerCallback {
            override fun onStopNavigation() { stopNav() }
            override fun onAutoDriveEnabled() { rt?.let { startSim() } }
        })
        scope.launch { NavState.pending.collectLatest { if (!nav) invalidate() } }
        // อัปเดตสีจราจรทุก 2 นาที (และรับคีย์ใหม่ถ้าเพิ่งใส่บนมือถือ)
        scope.launch {
            while (isActive) {
                delay(120_000)
                val k = TomTom.key(carContext)
                if (k != ttKey) { ttKey = k; map.setTraffic(k) } else map.refreshTraffic()
            }
        }
    }

    /* ---------- ตำแหน่ง GPS ---------- */
    private val locL = LocationListener { l: Location -> if (simJob == null) onPos(doubleArrayOf(l.longitude, l.latitude), if (l.hasBearing()) l.bearing.toDouble() else null, if (l.hasSpeed()) l.speed.toDouble() else null) }

    @SuppressLint("MissingPermission")
    override fun onStart(owner: LifecycleOwner) {
        if (!hasLoc()) return
        try { lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, locL, Looper.getMainLooper()) } catch (_: Exception) {}
        try { lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 3000L, 0f, locL, Looper.getMainLooper()) } catch (_: Exception) {}
        try { lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)?.let { onPos(doubleArrayOf(it.longitude, it.latitude), null, 0.0) } } catch (_: Exception) {}
    }
    override fun onStop(owner: LifecycleOwner) { lm.removeUpdates(locL) }
    override fun onDestroy(owner: LifecycleOwner) {
        stopSim(); if (nav) try { navMgr.navigationEnded() } catch (_: Exception) {}
        voice.shutdown(); map.release(); scope.cancel()
    }
    private fun hasLoc() = ContextCompat.checkSelfPermission(carContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun onPos(p: DoubleArray, heading: Double?, speed: Double?) {
        val prev = me; me = p
        meSpeed = speed ?: meSpeed
        if (heading != null && meSpeed > 1) meHead = heading else if (prev != null && Geo.dist(prev, p) > 3) meHead = Geo.brg(prev, p)
        if (nav) tick() else { map.setMe(p, meHead); if (prev == null) map.follow(p, 0.0, 15.5, 0.0, 600) }
    }

    /* ---------- เริ่ม / จบ ---------- */
    fun startTo(d: Dest, simulate: Boolean = false) {
        dest = d; loading = true; invalidate()
        val from = me
        if (from == null) { CarToastHelper.show(carContext, "ยังไม่มีตำแหน่ง GPS"); loading = false; invalidate(); return }
        scope.launch {
            try {
                val r = withContext(Dispatchers.IO) { Route.fetch(listOf(from, doubleArrayOf(d.lng, d.lat)), if (meSpeed > 2) meHead else null) }
                rt = r; loading = false; arrived = false
                map.setRoute(r.coords)
                nav = true; follow = true; spoken.clear(); lastStep = -1; turnN = -1; offCount = 0
                tEtaSec = -1.0; oldRoute = null; lastTT = 0L; slowSince = 0L; ttKey = TomTom.key(carContext)
                try { navMgr.navigationStarted() } catch (_: Exception) {}
                voice.say("เริ่มนำทาง ไป " + d.label.ifEmpty { "จุดหมาย" })
                if (simulate) startSim() else tick()
            } catch (e: Exception) {
                loading = false; CarToastHelper.show(carContext, "หาเส้นทางไม่ได้ ลองอีกครั้ง"); invalidate()
            }
        }
    }
    private fun stopNav() {
        stopSim(); nav = false; rt = null; gStep = null; arrived = false
        map.setRoute(null); map.setTurn(null, 0.0); map.hideJunction(); tEtaSec = -1.0; oldRoute = null
        try { navMgr.navigationEnded() } catch (_: Exception) {}
        me?.let { map.follow(it, 0.0, 15.5, 0.0, 600) }
        invalidate()
    }

    /* ---------- ทดลองขับ ---------- */
    private fun startSim() {
        val r = rt ?: return
        stopSim()
        simJob = scope.launch {
            var d = 0.0; val v = 50 / 3.6
            while (isActive && d < r.total) {
                val nx = r.steps.firstOrNull { it.startDist > d + 1 }
                val sp = if (nx != null && nx.startDist - d < 120) v * 0.55 else v
                d += sp * 0.5
                val p = r.pointAt(d); val q = r.pointAt(d + 8)
                onPos(p, Geo.brg(p, q), sp)
                delay(500)
            }
            simJob = null
        }
    }
    private fun stopSim() { simJob?.cancel(); simJob = null }

    /* ---------- ทุกครั้งที่ตำแหน่งเปลี่ยน ---------- */
    private fun tick() {
        val r = rt ?: return; val p = me ?: return
        val s = r.snap(p)
        if (s.d > 45) offCount++ else offCount = 0
        if (offCount >= 3 && System.currentTimeMillis() - lastReroute > 8000) { reroute(); return }

        var k = 0
        for (i in r.steps.indices) if (r.steps[i].startDist <= s.along + 2) k = i else break
        val next = r.steps.getOrNull(k + 1)
        val remain = r.total - s.along
        if (remain < 25 || (next == null && remain < 40)) {
            map.hideJunction()
            if (!arrived) { arrived = true; voice.say("ถึงจุดหมายแล้ว"); scope.launch { delay(3000); stopNav() } }
            return
        }
        map.setRoute(listOf(s.pt) + r.coords.subList(min(s.i + 1, r.coords.size), r.coords.size))
        gStep = next; gAfter = r.steps.getOrNull(k + 2)
        gDist = if (next != null) next.startDist - s.along else remain
        gRemain = remain; gSec = r.duration * (remain / r.total)
        if (tEtaSec > 0) gSec = tEtaSec * min(1.0, remain / max(1.0, r.total - tEtaAlong))
        if (next != null) {
            if (turnN != k + 1) {
                turnN = k + 1
                if (next.type != "arrive") {
                    val pts = ArrayList<DoubleArray>(); var d = max(0.0, next.startDist - 35)
                    while (d <= min(r.total, next.startDist + 22)) { pts.add(r.pointAt(d)); d += 2 }
                    if (pts.size >= 3) map.setTurn(pts, Geo.brg(pts[pts.size - 3], pts.last())) else map.setTurn(null, 0.0)
                } else map.setTurn(null, 0.0)
            }
            speak(k + 1, next, gAfter, gDist)
            if (gDist < 450 && next.type != "arrive" && next.type != "depart") {
                val a = r.pointAt(next.startDist - 60)
                map.showJunction(next.location, Geo.brg(a, next.location), Thai.fmtD(gDist))
            } else map.hideJunction()
        }
        val onRoute = s.d < 30
        val pos = if (onRoute) s.pt else p
        val head = if (onRoute) Geo.brg(r.pointAt(s.along), r.pointAt(s.along + 30)) else meHead
        map.setMe(pos, head)
        if (follow) {
            val junction = next != null && gDist < 280 && next.type != "arrive"
            val zoom = if (junction) 18.2 else if (meSpeed > 22) 15.8 else 16.9
            val tilt = if (tilt3D) (if (junction) 68.0 else 58.0) else 0.0
            map.follow(pos, head, zoom, tilt, if (simJob != null) 480 else 950)
        }
        invalidate()
        updateTrip()
        trafficWatch(s.along, gDist)
    }

    private fun speak(n: Int, next: RStep, after: RStep?, d: Double) {
        val sp = spoken.getOrPut(n) { mutableSetOf() }
        val txt = Thai.instr(next)
        val then = if (after != null && after.startDist - next.startDist < 150) " แล้ว" + Thai.instr(after) else ""
        if (n != lastStep) { lastStep = n; if (d > 1500) { voice.say("ตรงไปอีก " + Thai.sayD(d)); sp.add("far") } }
        val far = if (meSpeed > 20) 900.0 else 500.0; val mid = if (meSpeed > 20) 350.0 else 180.0; val now = if (meSpeed > 20) 80.0 else 40.0
        if (d <= far && d > mid + 60 && "a" !in sp) { sp.add("a"); voice.say("อีก " + Thai.sayD(d) + " " + txt) }
        else if (d <= mid && d > now + 20 && "b" !in sp) { sp.addAll(listOf("a", "b")); voice.say("อีก " + Thai.sayD(d) + " " + txt + then) }
        else if (d <= now && "c" !in sp) { sp.addAll(listOf("a", "b", "c")); voice.say(txt + then) }
    }

    private fun reroute() {
        val d = dest ?: return; val p = me ?: return
        lastReroute = System.currentTimeMillis(); offCount = 0
        voice.say("กำลังคำนวณเส้นทางใหม่")
        scope.launch {
            try {
                val r = withContext(Dispatchers.IO) { Route.fetch(listOf(p, doubleArrayOf(d.lng, d.lat)), if (meSpeed > 2) meHead else null) }
                rt = r; spoken.clear(); lastStep = -1; turnN = -1; tEtaSec = -1.0; lastTT = System.currentTimeMillis() - 150_000; map.setRoute(r.coords); tick()
            } catch (_: Exception) {}
        }
    }

    /* ---------- เลี่ยงรถติด ---------- */
    private fun trafficWatch(along: Double, dMan: Double) {
        if (ttKey == null || !nav) return
        val now = System.currentTimeMillis()
        if (meSpeed < 1.5 && dMan > 150) { if (slowSince == 0L) slowSince = now } else slowSince = 0L
        val stuck = slowSince != 0L && now - slowSince > 90_000 && now - lastTT > 60_000
        if (stuck || now - lastTT > 180_000) { if (stuck) slowSince = now; evalTraffic(along) }
    }
    /** เทียบเส้นปัจจุบัน (นับรถติด) กับเส้นที่เร็วที่สุดตอนนี้ ถ้าเร็วกว่าชัดเจนก็เปลี่ยนให้ */
    private fun evalTraffic(along: Double) {
        val key = ttKey ?: return; val r = rt ?: return; val p = me ?: return; val d = dest ?: return
        if (ttBusy || r.total - along < 1500) return
        ttBusy = true; lastTT = System.currentTimeMillis()
        scope.launch {
            try {
                val to = doubleArrayOf(d.lng, d.lat)
                val support = ArrayList<DoubleArray>(); val step = max(60.0, (r.total - along) / 280)
                var x = along; while (x < r.total) { support.add(r.pointAt(x)); x += step }; support.add(r.coords.last())
                val (cur, best) = withContext(Dispatchers.IO) {
                    val a = async { TomTom.route(key, p, to, support) }; val b = async { TomTom.route(key, p, to, null) }
                    a.await() to b.await()
                }
                tEtaSec = cur.sec; tEtaDelay = cur.delay; tEtaAlong = along
                val save = cur.sec - best.sec
                if (save >= 180 && save >= cur.sec * 0.1 && best.points.size > 10) {
                    val vias = (1..8).map { best.points[best.points.size * it / 9] }
                    val nr = withContext(Dispatchers.IO) { Route.fetch(listOf(p) + vias + listOf(to)) }
                    if (abs(nr.total - best.length) <= best.length * 0.25 && rt === r) {
                        oldRoute = r; rt = nr; spoken.clear(); lastStep = -1; turnN = -1
                        tEtaSec = best.sec; tEtaDelay = best.delay; tEtaAlong = 0.0
                        map.setRoute(nr.coords)
                        undoUntil = System.currentTimeMillis() + 15_000
                        voice.say("รถติดข้างหน้า เปลี่ยนเป็นเส้นทางใหม่ เร็วขึ้นประมาณ ${(save / 60).roundToInt()} นาที")
                        CarToastHelper.show(carContext, "เปลี่ยนเส้นเลี่ยงรถติด เร็วขึ้น ~${(save / 60).roundToInt()} นาที")
                        scope.launch { delay(15_500); invalidate() }
                        tick()
                    }
                }
                invalidate()
            } catch (_: Exception) {
            } finally { ttBusy = false }
        }
    }
    private fun undoTraffic() {
        val o = oldRoute ?: return
        rt = o; oldRoute = null; undoUntil = 0; tEtaSec = -1.0; spoken.clear(); lastStep = -1; turnN = -1
        map.setRoute(o.coords); voice.say("กลับไปใช้เส้นทางเดิม"); tick()
    }

    /* ---------- ข้อมูลส่งให้หน้าปัด/จอรถ ---------- */
    private fun distance(m: Double): Distance =
        if (m < 1000) Distance.create(max(10.0, (m / 10).roundToInt() * 10.0), Distance.UNIT_METERS)
        else Distance.create((m / 100).roundToInt() / 10.0, Distance.UNIT_KILOMETERS)

    private fun estimate(): TravelEstimate =
        TravelEstimate.Builder(distance(gRemain), DateTimeWithZone.create(System.currentTimeMillis() + (gSec * 1000).toLong(), TimeZone.getDefault()))
            .setRemainingTimeSeconds(gSec.toLong())
            .apply { if (tEtaSec > 0) setRemainingTimeColor(if (tEtaDelay >= 300) CarColor.RED else if (tEtaDelay >= 60) CarColor.YELLOW else CarColor.GREEN) }
            .build()

    private fun icon(b: android.graphics.Bitmap) = CarIcon.Builder(IconCompat.createWithBitmap(b)).build()

    private fun turnAng(s: RStep) = ((s.bearingAfter - s.bearingBefore + 540) % 360) - 180

    private fun maneuverType(s: RStep): Int {
        val m = s.modifier
        val L = m.contains("left"); val R = m.contains("right")
        return when (s.type) {
            "depart" -> Maneuver.TYPE_DEPART
            "arrive" -> if (L) Maneuver.TYPE_DESTINATION_LEFT else if (R) Maneuver.TYPE_DESTINATION_RIGHT else Maneuver.TYPE_DESTINATION
            "roundabout", "rotary" -> Maneuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CW
            "exit roundabout", "exit rotary" -> Maneuver.TYPE_ROUNDABOUT_EXIT_CW
            "fork" -> if (L) Maneuver.TYPE_FORK_LEFT else if (R) Maneuver.TYPE_FORK_RIGHT else Maneuver.TYPE_STRAIGHT
            "merge" -> if (L) Maneuver.TYPE_MERGE_LEFT else if (R) Maneuver.TYPE_MERGE_RIGHT else Maneuver.TYPE_MERGE_SIDE_UNSPECIFIED
            "on ramp" -> when (m) { "left", "sharp left" -> Maneuver.TYPE_ON_RAMP_NORMAL_LEFT; "slight left" -> Maneuver.TYPE_ON_RAMP_SLIGHT_LEFT
                "right", "sharp right" -> Maneuver.TYPE_ON_RAMP_NORMAL_RIGHT; "slight right" -> Maneuver.TYPE_ON_RAMP_SLIGHT_RIGHT; else -> Maneuver.TYPE_STRAIGHT }
            "off ramp" -> when (m) { "left", "sharp left" -> Maneuver.TYPE_OFF_RAMP_NORMAL_LEFT; "slight left" -> Maneuver.TYPE_OFF_RAMP_SLIGHT_LEFT
                "right", "sharp right" -> Maneuver.TYPE_OFF_RAMP_NORMAL_RIGHT; "slight right" -> Maneuver.TYPE_OFF_RAMP_SLIGHT_RIGHT; else -> Maneuver.TYPE_STRAIGHT }
            else -> when (m) {
                "left" -> Maneuver.TYPE_TURN_NORMAL_LEFT; "right" -> Maneuver.TYPE_TURN_NORMAL_RIGHT
                "slight left" -> Maneuver.TYPE_TURN_SLIGHT_LEFT; "slight right" -> Maneuver.TYPE_TURN_SLIGHT_RIGHT
                "sharp left" -> Maneuver.TYPE_TURN_SHARP_LEFT; "sharp right" -> Maneuver.TYPE_TURN_SHARP_RIGHT
                "uturn" -> Maneuver.TYPE_U_TURN_RIGHT  // ไทยขับชิดซ้าย กลับรถทางขวา
                else -> Maneuver.TYPE_STRAIGHT
            }
        }
    }

    private fun laneShape(ind: String) = when (ind) {
        "left" -> LaneDirection.SHAPE_NORMAL_LEFT; "slight left" -> LaneDirection.SHAPE_SLIGHT_LEFT; "sharp left" -> LaneDirection.SHAPE_SHARP_LEFT
        "right" -> LaneDirection.SHAPE_NORMAL_RIGHT; "slight right" -> LaneDirection.SHAPE_SLIGHT_RIGHT; "sharp right" -> LaneDirection.SHAPE_SHARP_RIGHT
        "uturn" -> LaneDirection.SHAPE_U_TURN_RIGHT; "straight", "none" -> LaneDirection.SHAPE_STRAIGHT
        else -> LaneDirection.SHAPE_UNKNOWN
    }

    private fun carStep(s: RStep, withLanes: Boolean): androidx.car.app.navigation.model.Step {
        val type = maneuverType(s)
        val mb = Maneuver.Builder(type).setIcon(icon(Icons.maneuver(s.type, s.modifier, s.exit, turnAng(s))))
        if (type == Maneuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CW) mb.setRoundaboutExitNumber(max(1, s.exit))
        val b = androidx.car.app.navigation.model.Step.Builder(Thai.instr(s)).setManeuver(mb.build())
        Thai.road(s).takeIf { it.isNotEmpty() }?.let { b.setRoad(it) }
        if (withLanes && s.lanes.size > 1) {
            s.lanes.forEach { (ind, ok) ->
                val lb = Lane.Builder()
                (ind.ifEmpty { listOf("straight") }).forEach { lb.addDirection(LaneDirection.create(laneShape(it), ok)) }
                b.addLane(lb.build())
            }
            b.setLanesImage(icon(Icons.lanes(s.lanes)))
        }
        return b.build()
    }

    private fun updateTrip() {
        val st = gStep ?: return
        try {
            val est = estimate()
            val trip = Trip.Builder()
                .addStep(carStep(st, false), est)
                .addDestination(Destination.Builder().setName(dest?.label?.ifEmpty { "จุดหมาย" } ?: "จุดหมาย").build(), est)
                .build()
            navMgr.updateTrip(trip)
        } catch (_: Exception) {}
    }

    /* ---------- หน้าจอ ---------- */
    private fun act(title: String, onClick: () -> Unit) = Action.Builder().setTitle(title).setOnClickListener(onClick).build()

    override fun onGetTemplate(): Template {
        if (!hasLoc()) {
            return MessageTemplate.Builder("เปิดแอพขับสบายบนมือถือ แล้วกดอนุญาตตำแหน่งก่อนนะคะ").setTitle("ขับสบาย").build()
        }
        val b = NavigationTemplate.Builder()
        val strip = ActionStrip.Builder()
        if (nav && rt != null) {
            gStep?.let { st ->
                val ri = RoutingInfo.Builder().setCurrentStep(carStep(st, gDist < 1200), distance(gDist))
                gAfter?.let { af -> if (af.startDist - st.startDist < 400) ri.setNextStep(carStep(af, false)) }
                b.setNavigationInfo(ri.build())
                b.setDestinationTravelEstimate(estimate())
            }
            strip.addAction(act("จบ") { stopNav() })
            if (oldRoute != null && System.currentTimeMillis() < undoUntil) strip.addAction(act("เส้นเดิม") { undoTraffic() })
            strip.addAction(act(if (tilt3D) "2D" else "3D") { tilt3D = !tilt3D; tick() })
            if (oldRoute == null || System.currentTimeMillis() >= undoUntil)
                strip.addAction(act(if (voice.muted) "เปิดเสียง" else "ปิดเสียง") { voice.muted = !voice.muted; invalidate() })
        } else if (loading) {
            b.setNavigationInfo(RoutingInfo.Builder().setLoading(true).build())
            strip.addAction(act("ยกเลิก") { loading = false; invalidate() })
        } else {
            strip.addAction(act("ค้นหา") { screenManager.push(SearchScreen(carContext) { d -> startTo(d) }) })
            th.khabsabai.Places.home(carContext)?.let { h -> strip.addAction(act("บ้าน") { startTo(Dest(h.lat, h.lng, "บ้าน")) }) }
            NavState.pending.value?.let { d ->
                val name = d.label.ifEmpty { "จุดจากมือถือ" }.take(18)
                strip.addAction(act("ไป: $name") { startTo(d) })
                strip.addAction(act("ทดลองขับ") { startTo(d, true) })
            }
        }
        b.setActionStrip(strip.build())
        val mapStrip = ActionStrip.Builder().addAction(Action.PAN)
        if (nav && !follow) mapStrip.addAction(Action.Builder().setIcon(icon(Icons.puck(64))).setOnClickListener { follow = true; tick() }.build())
        b.setMapActionStrip(mapStrip.build())
        return b.build()
    }
}

/** แจ้งเตือนสั้นๆ บนจอรถ */
object CarToastHelper {
    fun show(c: CarContext, t: String) { try { androidx.car.app.CarToast.makeText(c, t, androidx.car.app.CarToast.LENGTH_LONG).show() } catch (_: Exception) {} }
}
