package th.khabsabai.car

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.*
import kotlinx.coroutines.*
import org.json.JSONArray
import th.khabsabai.Dest
import th.khabsabai.Geo
import th.khabsabai.Http
import th.khabsabai.NavState

/** ค้นหาปลายทางบนจอรถ (ใช้ตอนจอดรถ) */
class SearchScreen(car: CarContext, private val onPick: (Dest) -> Unit) : Screen(car) {
    private val scope = MainScope()
    private var results: List<Dest> = emptyList()
    private var loading = false
    private var job: Job? = null

    init {
        lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
            override fun onDestroy(owner: androidx.lifecycle.LifecycleOwner) { scope.cancel() }
        })
    }

    private fun search(q: String) {
        job?.cancel()
        if (q.trim().length < 2) { results = emptyList(); invalidate(); return }
        loading = true; invalidate()
        job = scope.launch {
            delay(400)
            val list = withContext(Dispatchers.IO) {
                try {
                    Geo.coordsFrom(q)?.let { return@withContext listOf(it.copy(label = "พิกัด " + q.trim())) }
                    val js = JSONArray(Http.get("https://nominatim.openstreetmap.org/search?format=jsonv2&limit=8&countrycodes=th&accept-language=th&q=" + Http.enc(q)))
                    (0 until js.length()).map { i ->
                        val o = js.getJSONObject(i)
                        Dest(o.getString("lat").toDouble(), o.getString("lon").toDouble(),
                            o.optString("name").ifEmpty { o.optString("display_name").substringBefore(",") })
                    }
                } catch (e: Exception) { emptyList() }
            }
            results = list; loading = false; invalidate()
        }
    }

    override fun onGetTemplate(): Template {
        val items = ItemList.Builder()
        val pend = NavState.pending.value
        val all = (if (pend != null) listOf(pend.copy(label = "จากมือถือ: " + pend.label.ifEmpty { "จุดที่ตั้งไว้" })) else emptyList()) + results
        all.forEach { d ->
            items.addItem(Row.Builder().setTitle(d.label.ifEmpty { "ไม่มีชื่อ" })
                .setOnClickListener { screenManager.pop(); onPick(d) }.build())
        }
        items.setNoItemsMessage("พิมพ์ชื่อสถานที่ หรือพิกัด เช่น 13.7563, 100.5018")
        val b = SearchTemplate.Builder(object : SearchTemplate.SearchCallback {
            override fun onSearchTextChanged(t: String) { search(t) }
            override fun onSearchSubmitted(t: String) { search(t) }
        }).setHeaderAction(Action.BACK).setShowKeyboardByDefault(true).setSearchHint("ค้นหาปลายทาง")
        if (loading) b.setLoading(true) else b.setItemList(items.build())
        return b.build()
    }
}
