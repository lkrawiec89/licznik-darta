package pl.licznikdarta

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

class DartVisionTest {

    private fun label(x: Double, y: Double) = BoardGeometry.throwAt(x, y).label()

    @Test
    fun geometry_segmentsAndRings() {
        assertEquals("BULL", label(0.0, 0.0))
        assertEquals("25", label(10.0, 0.0))
        assertEquals("20", label(0.0, -50.0))
        assertEquals("T20", label(0.0, -103.0))
        assertEquals("D20", label(0.0, -166.0))
        assertEquals("0", label(0.0, -175.0))
        assertEquals("6", label(60.0, 0.0))
        assertEquals("3", label(0.0, 60.0))
        assertEquals("T11", label(-103.0, 0.0))
        // Granica 20/1 leży 9° w prawo od pionu.
        val r = 60.0
        assertEquals("20", label(r * sin(Math.toRadians(8.0)), -r * cos(Math.toRadians(8.0))))
        assertEquals("1", label(r * sin(Math.toRadians(10.0)), -r * cos(Math.toRadians(10.0))))
    }

    /** Widok pod kątem: tarcza ściśnięta w pionie i przechylona perspektywicznie. */
    private fun perspectiveCalibration(): Pair<BoardCalibration, Homography> {
        val truth = Homography(doubleArrayOf(1.1, 0.15, 320.0, 0.02, 0.7, 240.0, 0.0, 0.0006, 1.0))
        val pts = BoardGeometry.CALIBRATION_BOARD.map { truth.map(it[0], it[1]) }.toTypedArray()
        return BoardCalibration(pts) to truth
    }

    @Test
    fun calibration_recoversPerspective() {
        val (cal, truth) = perspectiveCalibration()
        for ((bx, by) in listOf(0.0 to 0.0, 50.0 to -103.0, -120.0 to 40.0, 10.0 to 160.0)) {
            val img = truth.map(bx, by)
            val back = cal.imageToBoard.map(img[0], img[1])
            assertEquals(bx, back[0], 1e-6)
            assertEquals(by, back[1], 1e-6)
        }
    }

    private val w = 640
    private val h = 480

    private fun background(): ByteArray = ByteArray(w * h) { i -> (90 + (i % 7) * 3).toByte() }

    /** Rysuje lotkę: cienki grot w (tx,ty), korpus wzdłuż kierunku (dx,dy), szerokie pióra na końcu. */
    private fun drawDart(img: ByteArray, tx: Double, ty: Double, dx: Double, dy: Double, length: Double = 70.0) {
        val n = hypot(dx, dy); val ux = dx / n; val uy = dy / n
        val steps = (length * 4).toInt()
        for (s in 0..steps) {
            val t = s / 4.0
            // Grot i korpus ~2 px, pióra w ostatnich 30% rozszerzają się do ~14 px.
            val half = if (t < length * 0.7) 1.0 else 1.0 + (t - length * 0.7) / (length * 0.3) * 7.0
            var k = -half
            while (k <= half) {
                val x = (tx + ux * t - uy * k).toInt(); val y = (ty + uy * t + ux * k).toInt()
                if (x in 0 until w && y in 0 until h) img[y * w + x] = 230.toByte()
                k += 0.5
            }
        }
    }

    private fun throwDart(det: DartDetector, base: ByteArray, withDart: ByteArray): DartDetection? {
        var found: DartDetection? = null
        val hand = base.copyOf().also { for (i in 0 until w * 60) it[(200 * w) + i] = 20 }
        // Ręka w kadrze (ruch), potem lotka w tarczy i spokój.
        det.feed(hand)
        repeat(10) { det.feed(withDart)?.let { found = it } }
        return found
    }

    @Test
    fun detector_findsDartsInSequence() {
        val (cal, truth) = perspectiveCalibration()
        val det = DartDetector(w, h, cal)
        var frame = background()
        repeat(3) { det.feed(frame) }

        val targets = listOf(
            Triple(0.0, -103.0, "T20"),     // potrójna 20
            Triple(0.0, 166.0, "D3"),       // podwójna 3
            Triple(-60.0, 0.0, "11")        // pojedyncza 11
        )
        val dirs = listOf(0.6 to 0.8, -0.5 to 0.85, 0.9 to 0.4)
        for ((i, t) in targets.withIndex()) {
            val tip = truth.map(t.first, t.second)
            val next = frame.copyOf()
            drawDart(next, tip[0], tip[1], dirs[i].first, dirs[i].second)
            val d = throwDart(det, frame, next)
            assertNotNull("Nie wykryto lotki ${t.third}", d)
            assertEquals("${t.third} @ ${d!!.boardX},${d.boardY}", t.third, d.dart.label())
            frame = next
        }
    }

    @Test
    fun detector_waitsForEmptyBoardAfterThreeDarts() {
        val (cal, truth) = perspectiveCalibration()
        val det = DartDetector(w, h, cal)
        val empty = background()
        repeat(3) { det.feed(empty) }
        val frames = mutableListOf(empty)
        for ((bx, by) in listOf(0.0 to -103.0, 60.0 to 0.0, -60.0 to 0.0)) {
            val next = frames.last().copyOf()
            val tip = truth.map(bx, by)
            drawDart(next, tip[0], tip[1], 0.6, 0.8)
            assertNotNull(throwDart(det, frames.last(), next))
            frames.add(next)
        }
        assertEquals(3, det.dartsInTurn)
        // Wyjmowanie po jednej lotce nie jest rzutem.
        assertNull(throwDart(det, frames[3], frames[2]))
        assertNull(throwDart(det, frames[2], frames[1]))
        assertFalse(det.turnCleared)
        assertNull(throwDart(det, frames[1], empty))
        assertTrue(det.turnCleared)
        assertEquals(0, det.dartsInTurn)
    }

    @Test
    fun detector_ignoresBigChangeAndNoise() {
        val (cal, _) = perspectiveCalibration()
        val det = DartDetector(w, h, cal)
        val base = background()
        repeat(3) { det.feed(base) }
        // Ktoś stoi przed tarczą: zmienia się większość obrazu.
        val person = ByteArray(w * h) { 15 }
        assertNull(throwDart(det, base, person))
        // Po powrocie do pustej tarczy też nic nie zostaje wykryte.
        assertNull(throwDart(det, person, base))
    }
}
