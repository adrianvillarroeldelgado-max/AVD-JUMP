package com.salto240

import android.content.Context
import android.graphics.Bitmap
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Medición en vivo (sistema mixto).
 *
 * 1. Mientras se graba, la vista previa (30–60 fps) se vigila con la misma franja del suelo y el mismo
 *    algoritmo de AutoDetect. Así se sabe al instante que hubo un salto y se muestra un valor provisional.
 * 2. Medio segundo después del aterrizaje se detiene la grabación y se analiza solo el tramo del salto
 *    en el video de 240 fps. Ese es el valor definitivo (±1 cuadro = ±4 ms).
 *
 * Los tiempos de la vista previa salen de las marcas de tiempo del sensor, no del número de cuadros,
 * así que el valor provisional es correcto aunque la vista previa pierda cuadros.
 */
class LiveDetector(private val test: TestType) {

    /** Salto visto en la vista previa. Tiempos en segundos desde el primer cuadro de la grabación. */
    data class Live(
        val takeoffS: Double?,
        val landingS: Double?,
        val contactS: Double?,
        val eventsS: List<Double>,
        val previewFps: Double
    ) {
        val flightS: Double? get() = if (takeoffS != null && landingS != null) landingS - takeoffS else null
        val contactTimeS: Double? get() = if (contactS != null && takeoffS != null) takeoffS - contactS else null
    }

    private val ts = ArrayList<Long>()
    private val strips = ArrayList<FloatArray>()
    private var originNs = 0L
    private var lastRunNs = 0L

    fun reset() {
        ts.clear(); strips.clear(); lastRunNs = 0L; originNs = 0L
    }

    /** Tiempo tras el último aterrizaje antes de dar el salto por terminado. */
    private val settleS = if (test.isRepeated) 1.2 else 0.45
    /** Se conservan los últimos segundos de vista previa (el salto y el apoyo previo caben de sobra). */
    private val keepS = if (test.isRepeated) 14.0 else 6.0

    /**
     * Agrega un cuadro de la vista previa (llamar siempre desde el mismo hilo, no el principal).
     * Devuelve el salto cuando el atleta ya aterrizó y se estabilizó.
     */
    fun add(tNs: Long, strip: FloatArray): Live? {
        if (ts.isNotEmpty() && tNs <= ts.last()) return null
        if (ts.isEmpty()) originNs = tNs
        ts.add(tNs); strips.add(strip)
        while (ts.size > 2 && (tNs - ts[0]) / 1e9 > keepS) { ts.removeAt(0); strips.removeAt(0) }
        val dur = (tNs - ts[0]) / 1e9
        if (dur < 1.0 || strips.size < 15) return null
        if (tNs - lastRunNs < 150_000_000L) return null
        lastRunNs = tNs

        val fps = (strips.size - 1) / dur
        val r = AutoDetect.detect(strips, fps.roundToInt().coerceAtLeast(10), test)
        fun sec(i: Int) = (ts[i.coerceIn(0, ts.size - 1)] - originNs) / 1e9
        val now = (tNs - originNs) / 1e9
        // El atleta debe estar quieto sobre el suelo antes de despegar (descarta a alguien que entra caminando).
        // En el Drop Jump el apoyo previo es el contacto corto tras la caída, así que no se exige.
        if (!test.isDrop) {
            val pre = r.preContact ?: return null
            if (pre / fps < 0.25) return null
        }

        return if (test.isRepeated) {
            val ev = r.events
            if (ev.size < 2 || ev.size % 2 != 0) return null
            if (sec(ev.last()) > now - settleS) return null
            Live(sec(ev.first()), sec(ev.last()), null, ev.map { sec(it) }, fps)
        } else {
            val to = r.takeoff ?: return null
            val ld = r.landing ?: return null
            if (sec(ld) > now - settleS) return null
            if (sec(ld) - sec(to) > 1.0) return null   // más de 1 s "en el aire": salió del encuadre, no es un salto
            if (test.isDrop && r.contact == null) return null
            Live(sec(to), sec(ld), r.contact?.let { sec(it) }, emptyList(), fps)
        }
    }

    companion object {
        /** Tramo del video de alta velocidad (en cuadros) que contiene el salto, con margen. */
        fun window(l: Live, test: TestType, fps: Int, frameCount: Int): IntRange {
            val startS = when {
                test.isRepeated -> (l.eventsS.firstOrNull() ?: l.takeoffS ?: 0.0) - 1.0
                test.isDrop -> (l.contactS ?: l.takeoffS ?: 0.0) - 1.0
                else -> (l.takeoffS ?: 0.0) - 1.0
            }
            val endS = (l.eventsS.lastOrNull()?.takeIf { test.isRepeated } ?: l.landingS ?: 0.0) + 0.45
            val a = (startS * fps).roundToInt().coerceIn(0, (frameCount - 1).coerceAtLeast(0))
            val b = (endS * fps).roundToInt().coerceIn(a, (frameCount - 1).coerceAtLeast(a))
            return a..b
        }

        /** Grises de la banda del suelo en un cuadro de la vista previa (misma geometría que el video). */
        fun strip(b: Bitmap, floorV: Float): FloatArray {
            val cols = AutoDetect.COLS; val rows = AutoDetect.ROWS
            val y0 = AutoDetect.bandTop(floorV); val y1 = AutoDetect.bandBottom(floorV)
            val out = FloatArray(cols * rows)
            val row = IntArray(b.width)
            for (r in 0 until rows) {
                val v = y0 + (y1 - y0) * (r + 0.5f) / rows
                val py = (v * b.height).toInt().coerceIn(0, b.height - 1)
                b.getPixels(row, 0, b.width, 0, py, b.width, 1)
                for (c in 0 until cols) {
                    val u = AutoDetect.X0 + (AutoDetect.X1 - AutoDetect.X0) * (c + 0.5f) / cols
                    val px = (u * b.width).toInt().coerceIn(0, b.width - 1)
                    val p = row[px]
                    out[r * cols + c] = (((p shr 16) and 0xFF) * 3 + ((p shr 8) and 0xFF) * 6 + (p and 0xFF)) / 10f
                }
            }
            return out
        }
    }
}

/** Desplaza los índices de un resultado de AutoDetect (análisis de un tramo del video). */
fun AutoDetect.Result.shift(off: Int) = copy(
    takeoff = takeoff?.plus(off),
    landing = landing?.plus(off),
    contact = contact?.plus(off),
    events = events.map { it + off },
    takeoffSub = takeoffSub?.plus(off),
    landingSub = landingSub?.plus(off),
    contactSub = contactSub?.plus(off),
    eventsSub = eventsSub.map { it + off }
)

/** Cálculo de un salto simple a partir de las marcas en cuadros (lo comparten el análisis y el modo en vivo). */
object JumpCalc {

    data class Out(val jump: Jump, val detail: String)

    private fun f(p: String, vararg a: Any?) = String.format(Locale.getDefault(), p, *a)

    fun single(
        ctx: Context, test: TestType, athlete: String, fps: Int,
        takeoff: Int, landing: Int, contact: Int?,
        mass: Double?, box: Double?, load: Double?,
        takeoffSub: Double? = null, landingSub: Double? = null, contactSub: Double? = null
    ): Out? {
        // Con fracción de cuadro si la detección la calculó (despegue y aterrizaje entre dos cuadros).
        val toF = takeoffSub ?: takeoff.toDouble()
        val ldF = landingSub ?: landing.toDouble()
        val flightFrames = ldF - toF
        if (flightFrames <= 0) return null
        var tc: Double? = null
        if (test.isDrop) {
            val c = contact ?: return null
            tc = (toF - (contactSub ?: c.toDouble())) / fps
            if (tc <= 0) return null
        }
        val sub = takeoffSub != null && landingSub != null
        return fromFlight(test, athlete, flightFrames / fps, tc, mass, box, load, fps,
            if (sub) f("Medido a %d fps con fracción de cuadro (±%.1f ms)", fps, 250.0 / fps)
            else f("Medido a %d fps · ±1 cuadro = ±%.1f ms", fps, 1000.0 / fps))
    }

    /** Salto a partir del tiempo de vuelo (s) y, en Drop Jump, del contacto (s). Lo usa también el modo IA. */
    fun fromFlight(
        test: TestType, athlete: String, tv: Double, tc: Double?,
        mass: Double?, box: Double?, load: Double?, fps: Int, footer: String
    ): Out? {
        if (tv <= 0) return null
        val h = Calc.heightCm(tv)
        val sb = StringBuilder()
        sb.append(f("Vuelo %.0f ms · despegue %.2f m/s\n", tv * 1000, Calc.takeoffVelocity(tv)))
        var tcMs: Double? = null
        var rsi: Double? = null
        if (test.isDrop) {
            val c = tc ?: return null
            if (c <= 0) return null
            tcMs = c * 1000
            rsi = Calc.rsi(tv, c)
            sb.append(f("Contacto %.0f ms · RSI %.2f\n", tcMs, rsi))
        }
        val power = mass?.let { Calc.sayersPower(h, it) }
        if (power != null && mass != null && (load ?: 0.0) == 0.0)
            sb.append(f("Potencia %.0f W · %.1f W/kg\n", power, power / mass))
        sb.append(footer)
        val j = Jump(
            id = System.currentTimeMillis(),
            date = Store.today(),
            athlete = athlete,
            test = test,
            flightMs = tv * 1000,
            heightCm = (h * 10).roundToInt() / 10.0,
            contactMs = tcMs,
            rsi = rsi,
            boxCm = if (test.isDrop) box else null,
            massKg = mass,
            powerW = power,
            fps = fps,
            notes = "",
            loadKg = load
        )
        return Out(j, sb.toString())
    }

    /** Serie de saltos repetidos a partir de los vuelos y contactos (s). */
    fun repeated(athlete: String, flights: List<Double>, contacts: List<Double>, mass: Double?, fps: Int,
                 test: TestType = TestType.RJ): Jump? {
        if (flights.isEmpty()) return null
        val heights = flights.map { Calc.heightCm(it) }
        val rsis = flights.drop(1).zip(contacts).map { (f, c) -> Calc.rsi(f, c) }
        val meanH = heights.average()
        // Test 10/5: RSI = media de los 5 mejores saltos (Harper et al.); resto: media de la serie.
        val rsi = when {
            rsis.isEmpty() -> null
            test == TestType.RJ105 -> rsis.sortedDescending().take(5).average()
            else -> rsis.average()
        }
        return Jump(
            id = System.currentTimeMillis(),
            date = Store.today(),
            athlete = athlete,
            test = test,
            flightMs = flights.average() * 1000,
            heightCm = (meanH * 10).roundToInt() / 10.0,
            contactMs = if (contacts.isEmpty()) null else contacts.average() * 1000,
            rsi = rsi,
            boxCm = null,
            massKg = mass,
            powerW = null,
            fps = fps,
            notes = "",
            reps = heights.map { (it * 10).roundToInt() / 10.0 },
            repContacts = contacts.map { (it * 1000).roundToInt().toDouble() },
            fatiguePct = Calc.fatigue(heights)
        )
    }

    /** Texto de asimetría si la otra pierna ya se midió hoy. */
    fun asymmetryNote(ctx: Context, saved: Jump): String? {
        val other = when (saved.test) {
            TestType.CMJ_L -> TestType.CMJ_R
            TestType.CMJ_R -> TestType.CMJ_L
            TestType.DJ_L -> TestType.DJ_R
            TestType.DJ_R -> TestType.DJ_L
            else -> return null
        }
        val reactive = saved.test.isDrop
        fun value(j: Jump): Double? = if (reactive) j.rsi else j.heightCm
        val today = Store.ofAthlete(ctx, saved.athlete).filter { it.day == saved.day }
        val best = today.filter { it.test == saved.test }.mapNotNull { value(it) }.maxOrNull() ?: return null
        val isLeft = saved.test == TestType.CMJ_L || saved.test == TestType.DJ_L
        val otherBest = today.filter { it.test == other }.mapNotNull { value(it) }.maxOrNull()
            ?: return "Ahora mide la pierna ${if (isLeft) "derecha" else "izquierda"} para calcular la asimetría."
        val l = if (isLeft) best else otherBest
        val r = if (isLeft) otherBest else best
        val pct = Calc.asymmetry(l, r)
        val verdict = when {
            pct >= 15 -> "alta: conviene trabajo unilateral"
            pct >= 10 -> "moderada: vigilar"
            else -> "dentro de lo normal"
        }
        return if (reactive) f("Asimetría reactiva de hoy (RSI): %.1f %% (%s)\nIzquierda %.2f · derecha %.2f", pct, verdict, l, r)
        else f("Asimetría de hoy: %.1f %% (%s)\nIzquierda %.1f cm · derecha %.1f cm", pct, verdict, l, r)
    }
}
