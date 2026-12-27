package th.khabsabai.car

import android.content.Intent
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.validation.HostValidator
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import th.khabsabai.Geo
import th.khabsabai.NavState

/** จุดเข้าแอพบน Android Auto */
class KhabCarAppService : CarAppService() {
    // แอพใช้เอง: อนุญาตทุกโฮสต์ (Android Auto ในโหมดนักพัฒนา)
    override fun createHostValidator(): HostValidator = HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
    override fun onCreateSession(): Session = KhabSession()
}

class KhabSession : Session() {
    private var nav: NavScreen? = null

    override fun onCreateScreen(intent: Intent): Screen {
        NavState.carActive = true
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) { NavState.carActive = false }
        })
        val s = NavScreen(carContext)
        nav = s
        handle(intent)
        return s
    }

    override fun onNewIntent(intent: Intent) { handle(intent) }

    /** รับคำสั่ง "นำทางไปที่..." จากผู้ช่วยเสียง/แอพอื่นบนจอรถ (geo:lat,lng) */
    private fun handle(i: Intent) {
        if (i.action != CarContext.ACTION_NAVIGATE) return
        val u = i.data?.toString() ?: return
        val d = Geo.coordsFrom(u) ?: return
        nav?.startTo(d)
    }
}
