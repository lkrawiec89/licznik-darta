package pl.licznikdarta

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * Odczyt rzutów z obrazu jednego aparatu (bez zależności od Androida, testowalne na JVM).
 *
 * Współrzędne tarczy: milimetry, środek w (0,0), oś X w prawo, oś Y w dół (20 na górze).
 * Współrzędne obrazu: piksele bufora roboczego (szarość, już obrócony do pionu).
 */
object BoardGeometry {
    const val BULL_IN = 6.35
    const val BULL_OUT = 15.9
    const val TREBLE_IN = 99.0
    const val TREBLE_OUT = 107.0
    const val DOUBLE_IN = 162.0
    const val DOUBLE_OUT = 170.0

    /** Sektory zgodnie z ruchem wskazówek zegara, od góry. */
    val SECTORS = intArrayOf(20, 1, 18, 4, 13, 6, 10, 15, 2, 17, 3, 19, 7, 16, 8, 11, 14, 9, 12, 5)

    /** Punkty kalibracji: zewnętrzna krawędź podwójnego pola na środku 20, 6, 3 i 11. */
    val CALIBRATION_BOARD = arrayOf(
        doubleArrayOf(0.0, -DOUBLE_OUT),
        doubleArrayOf(DOUBLE_OUT, 0.0),
        doubleArrayOf(0.0, DOUBLE_OUT),
        doubleArrayOf(-DOUBLE_OUT, 0.0)
    )
    val CALIBRATION_NAMES = listOf("20", "6", "3", "11")

    fun throwAt(x: Double, y: Double): DartThrow {
        val r = hypot(x, y)
        if (r <= BULL_IN) return DartThrow(50, 2, 25)
        if (r <= BULL_OUT) return DartThrow(25, 1, 25)
        if (r > DOUBLE_OUT) return DartThrow(0, 0, 0)
        val seg = sectorAt(x, y)
        return when {
            r >= DOUBLE_IN -> DartThrow(seg * 2, 2, seg)
            r in TREBLE_IN..TREBLE_OUT -> DartThrow(seg * 3, 3, seg)
            else -> DartThrow(seg, 1, seg)
        }
    }

    fun sectorAt(x: Double, y: Double): Int {
        // Kąt mierzony od góry, zgodnie z ruchem wskazówek zegara.
        val deg = Math.toDegrees(atan2(x, -y))
        val norm = ((deg + 9.0) % 360.0 + 360.0) % 360.0
        return SECTORS[floor(norm / 18.0).toInt() % 20]
    }
}

/** Przekształcenie rzutowe 3x3 (macierz wierszami). */
class Homography(val m: DoubleArray) {
    fun map(x: Double, y: Double): DoubleArray {
        val w = m[6] * x + m[7] * y + m[8]
        return doubleArrayOf((m[0] * x + m[1] * y + m[2]) / w, (m[3] * x + m[4] * y + m[5]) / w)
    }

    fun inverse(): Homography {
        val a = m
        val c00 = a[4] * a[8] - a[5] * a[7]
        val c01 = a[5] * a[6] - a[3] * a[8]
        val c02 = a[3] * a[7] - a[4] * a[6]
        val det = a[0] * c00 + a[1] * c01 + a[2] * c02
        require(abs(det) > 1e-12) { "Macierz osobliwa" }
        val inv = doubleArrayOf(
            c00, a[2] * a[7] - a[1] * a[8], a[1] * a[5] - a[2] * a[4],
            c01, a[0] * a[8] - a[2] * a[6], a[2] * a[3] - a[0] * a[5],
            c02, a[1] * a[6] - a[0] * a[7], a[0] * a[4] - a[1] * a[3]
        )
        return Homography(DoubleArray(9) { inv[it] / det })
    }

    companion object {
        /** Wylicza przekształcenie z 4 par punktów src -> dst. Zwraca null przy złym układzie punktów. */
        fun fromPoints(src: Array<DoubleArray>, dst: Array<DoubleArray>): Homography? {
            val a = Array(8) { DoubleArray(9) }
            for (i in 0 until 4) {
                val (x, y) = src[i][0] to src[i][1]
                val (u, v) = dst[i][0] to dst[i][1]
                a[2 * i] = doubleArrayOf(x, y, 1.0, 0.0, 0.0, 0.0, -u * x, -u * y, u)
                a[2 * i + 1] = doubleArrayOf(0.0, 0.0, 0.0, x, y, 1.0, -v * x, -v * y, v)
            }
            for (col in 0 until 8) {
                var piv = col
                for (r in col + 1 until 8) if (abs(a[r][col]) > abs(a[piv][col])) piv = r
                if (abs(a[piv][col]) < 1e-12) return null
                val t = a[col]; a[col] = a[piv]; a[piv] = t
                for (r in 0 until 8) {
                    if (r == col) continue
                    val f = a[r][col] / a[col][col]
                    if (f == 0.0) continue
                    for (k in col until 9) a[r][k] -= f * a[col][k]
                }
            }
            val h = DoubleArray(9) { if (it < 8) a[it][8] / a[it][it] else 1.0 }
            return Homography(h)
        }
    }
}

/** Kalibracja: 4 punkty w obrazie odpowiadające [BoardGeometry.CALIBRATION_BOARD]. */
class BoardCalibration(val imagePoints: Array<DoubleArray>) {
    val boardToImage: Homography = Homography.fromPoints(BoardGeometry.CALIBRATION_BOARD, imagePoints)
        ?: throw IllegalArgumentException("Złe punkty kalibracji")
    val imageToBoard: Homography = boardToImage.inverse()

    fun throwAtImage(x: Double, y: Double): DartThrow {
        val b = imageToBoard.map(x, y)
        return BoardGeometry.throwAt(b[0], b[1])
    }
}

/** Wynik wykrycia: rzut, grot w obrazie i w mm na tarczy. */
data class DartDetection(val dart: DartThrow, val tipX: Double, val tipY: Double, val boardX: Double, val boardY: Double)

/**
 * Wykrywa nowe lotki, porównując klatki z obrazem odniesienia (tarcza przed rzutem).
 *
 * Przebieg: ruch → czekamy aż obraz się uspokoi → różnica względem odniesienia.
 * Mała różnica: nic. Różnica wielkości lotki: wykrycie i nowe odniesienie.
 * Duża różnica (ręka, wyjmowanie lotek, ktoś stoi przed tarczą): tylko nowe odniesienie.
 */
class DartDetector(
    val width: Int,
    val height: Int,
    private val calibration: BoardCalibration,
    private val diffThreshold: Int = 28,
    private val motionThreshold: Int = 18,
    private val settleFrames: Int = 6
) {
    enum class State { WAITING, MOVING }

    var state = State.WAITING
        private set
    /** Ostatnia różnica jako ułamek pikseli tarczy (do podglądu). */
    var lastChange = 0.0
        private set

    /** Lotki wykryte w bieżącej kolejce; po 3 czekamy, aż tarcza znów będzie pusta. */
    var dartsInTurn = 0
        private set
    /** Ustawiane, gdy po kolejce tarcza wróciła do stanu pustego (lotki wyjęte). Kasuje je odbiorca. */
    var turnCleared = false

    private var reference: ByteArray? = null
    private var emptyBoard: ByteArray? = null
    private var previous: ByteArray? = null
    private var stillCount = 0
    private val mask = BooleanArray(width * height)
    private val boardPixels: Int

    init {
        var n = 0
        val inv = calibration.imageToBoard
        for (y in 0 until height) for (x in 0 until width) {
            val b = inv.map(x + 0.5, y + 0.5)
            // Zapas poza podwójnym, bo lotki przy krawędzi wystają poza tarczę.
            if (hypot(b[0], b[1]) < BoardGeometry.DOUBLE_OUT * 1.35) {
                mask[y * width + x] = true; n++
            }
        }
        boardPixels = maxOf(n, 1)
    }

    fun resetReference() {
        reference = null
        emptyBoard = null
        dartsInTurn = 0
        previous = null
        stillCount = 0
        state = State.WAITING
    }

    /** Podaje kolejną klatkę (szarość, width*height). Zwraca wykrytą lotkę albo null. */
    fun feed(frame: ByteArray): DartDetection? {
        val prev = previous
        previous = frame.copyOf()
        if (reference == null) { reference = frame.copyOf(); emptyBoard = frame.copyOf(); return null }
        if (prev == null) return null

        val moving = changedFraction(prev, frame, motionThreshold) > 0.002
        if (moving) {
            state = State.MOVING
            stillCount = 0
            return null
        }
        if (state != State.MOVING) return null
        stillCount++
        if (stillCount < settleFrames) return null

        state = State.WAITING
        stillCount = 0
        val ref = reference!!
        val change = changedFraction(ref, frame, diffThreshold)
        lastChange = change
        reference = frame.copyOf()
        // Lotki wyjęte: obraz znów jak pusta tarcza na początku kolejki.
        if (dartsInTurn > 0 && changedFraction(emptyBoard!!, frame, diffThreshold) < 0.0008) {
            dartsInTurn = 0
            emptyBoard = frame.copyOf()
            turnCleared = true
            return null
        }
        if (dartsInTurn >= 3) return null
        if (dartsInTurn == 0 && change > 0.08) emptyBoard = frame.copyOf()
        // Lotka zajmuje ~0,1–8% obszaru tarczy, zależnie od odległości aparatu.
        if (change < 0.0008 || change > 0.08) return null
        val det = detectTip(ref, frame) ?: return null
        dartsInTurn++
        return det
    }

    private fun changedFraction(a: ByteArray, b: ByteArray, thr: Int): Double {
        var n = 0
        for (i in a.indices) {
            if (!mask[i]) continue
            if (abs((a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)) > thr) n++
        }
        return n.toDouble() / boardPixels
    }

    /** Największa plama różnicy; grot to węższy koniec plamy wzdłuż jej osi. */
    internal fun detectTip(ref: ByteArray, cur: ByteArray): DartDetection? {
        // Różnica w całym kadrze: pióra lotki przy krawędzi często wystają poza tarczę.
        val diff = BooleanArray(width * height)
        for (i in diff.indices) {
            diff[i] = abs((ref[i].toInt() and 0xFF) - (cur[i].toInt() and 0xFF)) > diffThreshold
        }
        val blob = largestBlob(diff) ?: return null
        if (blob.size < 12) return null

        var mx = 0.0; var my = 0.0
        for (p in blob) { mx += p % width; my += p / width }
        mx /= blob.size; my /= blob.size
        var sxx = 0.0; var syy = 0.0; var sxy = 0.0
        for (p in blob) {
            val dx = p % width - mx; val dy = p / width - my
            sxx += dx * dx; syy += dy * dy; sxy += dx * dy
        }
        // Oś główna plamy (największa wartość własna kowariancji).
        val tr = sxx + syy
        val det = sxx * syy - sxy * sxy
        val l1 = tr / 2 + sqrt(maxOf(tr * tr / 4 - det, 0.0))
        var ax = sxy; var ay = l1 - sxx
        if (abs(ax) + abs(ay) < 1e-9) { ax = 1.0; ay = 0.0 }
        val norm = hypot(ax, ay); ax /= norm; ay /= norm

        val ts = DoubleArray(blob.size)
        val ws = DoubleArray(blob.size)
        var tMin = Double.MAX_VALUE; var tMax = -Double.MAX_VALUE
        for ((i, p) in blob.withIndex()) {
            val dx = p % width - mx; val dy = p / width - my
            ts[i] = dx * ax + dy * ay
            ws[i] = abs(-dx * ay + dy * ax)
            if (ts[i] < tMin) tMin = ts[i]
            if (ts[i] > tMax) tMax = ts[i]
        }
        val len = tMax - tMin
        if (len < 3) return null
        // Porównanie szerokości obu końców (20% długości): lotki (pióra) są szerokie, grot wąski.
        val edge = len * 0.2
        // Miarą szerokości jest suma odległości od osi: szeroki koniec ma więcej i dalszych pikseli.
        var wLow = 0.0; var wHigh = 0.0
        for (i in ts.indices) {
            if (ts[i] <= tMin + edge) wLow += ws[i]
            if (ts[i] >= tMax - edge) wHigh += ws[i]
        }
        val lowIsTip = wLow <= wHigh
        val tTip = if (lowIsTip) tMin else tMax
        // Grot: średnia pikseli z samego końca (3% długości), żeby nie łapać pojedynczego szumu.
        val tipBand = maxOf(len * 0.03, 1.0)
        var tx = 0.0; var ty = 0.0; var nt = 0
        for ((i, p) in blob.withIndex()) {
            if (abs(ts[i] - tTip) <= tipBand) { tx += p % width; ty += p / width; nt++ }
        }
        if (nt == 0) return null
        tx = tx / nt + 0.5; ty = ty / nt + 0.5
        val b = calibration.imageToBoard.map(tx, ty)
        return DartDetection(BoardGeometry.throwAt(b[0], b[1]), tx, ty, b[0], b[1])
    }

    private fun largestBlob(on: BooleanArray): IntArray? {
        val seen = BooleanArray(on.size)
        val stack = IntArray(on.size)
        var best: IntArray? = null
        val cur = ArrayList<Int>()
        for (start in on.indices) {
            if (!on[start] || seen[start]) continue
            cur.clear()
            var sp = 0
            stack[sp++] = start; seen[start] = true
            while (sp > 0) {
                val p = stack[--sp]
                cur.add(p)
                val x = p % width; val y = p / width
                // 8-sąsiedztwo, z mostkiem przez 1 piksel przerwy w pionie/poziomie (cienki korpus lotki).
                for (dy in -2..2) for (dx in -2..2) {
                    if (dx == 0 && dy == 0) continue
                    if (abs(dx) == 2 && abs(dy) == 2) continue
                    val nx = x + dx; val ny = y + dy
                    if (nx < 0 || ny < 0 || nx >= width || ny >= height) continue
                    val q = ny * width + nx
                    if (on[q] && !seen[q]) { seen[q] = true; stack[sp++] = q }
                }
            }
            // Liczą się tylko plamy, które dotykają tarczy.
            if ((best == null || cur.size > best.size) && cur.any { mask[it] }) best = cur.toIntArray()
        }
        return best
    }
}
