package th.khabsabai.car

import android.graphics.*
import kotlin.math.*

/** วาดไอคอนลูกศรเลี้ยว / เลน / หมุดรถ เป็นรูปภาพสำหรับจอรถ */
object Icons {
    private val ANG = mapOf("straight" to 0.0, "slight right" to 40.0, "right" to 90.0, "sharp right" to 135.0,
        "slight left" to -40.0, "left" to -90.0, "sharp left" to -135.0)

    private fun paint(color: Int, w: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color; strokeWidth = w; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private fun fill(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; style = Paint.Style.FILL }

    /** ลูกศรตามท่าเลี้ยว (ระบบ 100x100 แล้วขยาย) */
    fun maneuver(type: String, mod: String, exit: Int, angle: Double?, size: Int = 128, color: Int = Color.WHITE): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp); val k = size / 100f; c.scale(k, k)
        val st = paint(color, 11f); val fl = fill(color)
        when {
            type == "arrive" -> {
                val p = Path().apply { moveTo(50f, 12f); cubicTo(35f, 12f, 24f, 23f, 24f, 37f); cubicTo(24f, 56f, 50f, 88f, 50f, 88f); cubicTo(50f, 88f, 76f, 56f, 76f, 37f); cubicTo(76f, 23f, 65f, 12f, 50f, 12f); close() }
                c.drawPath(p, fl); c.drawCircle(50f, 37f, 10f, fill(Color.argb(255, 11, 18, 34)))
            }
            (type == "roundabout" || type == "rotary") -> {
                val r = 21f; val cx = 50f; val cy = 46f
                c.drawCircle(cx, cy, r, paint(Color.argb(110, Color.red(color), Color.green(color), Color.blue(color)), 7f))
                val a = angle ?: 0.0
                // วนตามเข็มนาฬิกา (ขับชิดซ้ายแบบไทย) จากด้านล่างไปทางออก
                val sweep = (a + 180).toFloat()
                c.drawLine(50f, 96f, 50f, cy + r, st)
                c.drawArc(RectF(cx - r, cy - r, cx + r, cy + r), 90f, sweep, false, st)
                val te = Math.toRadians(a + 360)
                val ex = (cx + r * sin(te)).toFloat(); val ey = (cy - r * cos(te)).toFloat()
                val ox = (ex + 17 * sin(te)).toFloat(); val oy = (ey - 17 * cos(te)).toFloat()
                c.drawLine(ex, ey, ox, oy, st); head(c, ox, oy, te, fl)
                if (exit > 0) c.drawText(exit.toString(), cx, cy + 8f, Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; textSize = 22f; textAlign = Paint.Align.CENTER; typeface = Typeface.DEFAULT_BOLD })
            }
            mod == "uturn" -> {
                val p = Path().apply { moveTo(34f, 92f); lineTo(34f, 44f); arcTo(RectF(34f, 28f, 66f, 60f), 180f, 180f); lineTo(66f, 58f) }
                c.drawPath(p, st); head(c, 66f, 76f, Math.PI, fl)
            }
            else -> {
                val a = Math.toRadians(ANG[mod] ?: 0.0)
                val ex = (50 + 30 * sin(a)).toFloat(); val ey = (48 - 30 * cos(a)).toFloat()
                c.drawPath(Path().apply { moveTo(50f, 94f); lineTo(50f, 48f); lineTo(ex, ey) }, st)
                head(c, (ex + 3 * sin(a)).toFloat(), (ey - 3 * cos(a)).toFloat(), a, fl)
            }
        }
        return bmp
    }
    private fun head(c: Canvas, x: Float, y: Float, a: Double, p: Paint) {
        val tx = (x + 16 * sin(a)).toFloat(); val ty = (y - 16 * cos(a)).toFloat()
        val bx = (13 * cos(a)).toFloat(); val by = (13 * sin(a)).toFloat()
        c.drawPath(Path().apply { moveTo(tx, ty); lineTo(x + bx, y + by); lineTo(x - bx, y - by); close() }, p)
    }

    /** แถวเลน: เลนที่ควรใช้เป็นสีขาว ที่เหลือสีเทา */
    fun lanes(lanes: List<Pair<List<String>, Boolean>>): Bitmap {
        val w = 64; val h = 64
        val bmp = Bitmap.createBitmap(w * lanes.size, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        lanes.forEachIndexed { i, (ind, ok) ->
            val m = (ind.firstOrNull() ?: "straight").let { if (it == "none") "straight" else it }
            val icon = maneuver("turn", m, 0, null, h, if (ok) Color.WHITE else Color.argb(110, 255, 255, 255))
            c.drawBitmap(icon, (i * w).toFloat(), 0f, null)
        }
        return bmp
    }

    /** หมุดรถบนแผนที่ */
    fun puck(size: Int = 96): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp); val k = size / 56f; c.scale(k, k)
        c.drawCircle(28f, 28f, 26f, fill(Color.argb(80, 34, 211, 238)))
        c.drawCircle(28f, 28f, 17f, fill(Color.argb(200, 8, 15, 30)))
        val p = Path().apply { moveTo(28f, 13f); lineTo(38f, 39f); lineTo(28f, 33f); lineTo(18f, 39f); close() }
        c.drawPath(p, Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = LinearGradient(0f, 13f, 0f, 39f, Color.rgb(103, 232, 249), Color.rgb(37, 99, 235), Shader.TileMode.CLAMP) })
        c.drawPath(p, paint(Color.WHITE, 2.2f).apply { strokeCap = Paint.Cap.BUTT })
        return bmp
    }

    /** หัวลูกศรสีขาวบนถนน */
    fun arrowHead(size: Int = 96): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Path().apply { moveTo(size / 2f, 8f); lineTo(size - 6f, size - 6f); lineTo(6f, size - 6f); close() }
        c.drawPath(p, fill(Color.WHITE)); c.drawPath(p, paint(Color.rgb(11, 47, 107), 7f))
        return bmp
    }
}
