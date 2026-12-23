package pl.licznikdarta

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.json.JSONArray
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.cos
import kotlin.math.sin

/** Punkty kalibracji zapisane jako ułamki szerokości/wysokości obrazu (niezależne od rozdzielczości). */
object CameraCalibrationStore {
    private fun file(ctx: Context) = File(ctx.filesDir, "camera_calibration.json")

    fun load(ctx: Context): List<Pair<Double, Double>>? = try {
        val a = JSONArray(file(ctx).readText())
        if (a.length() != 4) null else List(4) { val p = a.getJSONArray(it); p.getDouble(0) to p.getDouble(1) }
    } catch (_: Exception) { null }

    fun save(ctx: Context, pts: List<Pair<Double, Double>>) {
        val a = JSONArray()
        pts.forEach { a.put(JSONArray(listOf(it.first, it.second))) }
        file(ctx).writeText(a.toString())
    }
}

/** Klatka robocza: szarość obrócona do pionu, maks. 640 px dłuższego boku. */
private class GrayFrame(val width: Int, val height: Int, val data: ByteArray)

private fun ImageProxy.toUprightGray(): GrayFrame {
    val plane = planes[0]
    val buf = plane.buffer
    val src = ByteArray(buf.remaining()).also { buf.get(it) }
    val rowStride = plane.rowStride
    val pixStride = plane.pixelStride
    val step = maxOf(1, maxOf(width, height) / 640)
    val sw = width / step
    val sh = height / step
    val rot = imageInfo.rotationDegrees
    val (ow, oh) = if (rot == 90 || rot == 270) sh to sw else sw to sh
    val out = ByteArray(ow * oh)
    for (oy in 0 until oh) for (ox in 0 until ow) {
        val (sx, sy) = when (rot) {
            90 -> oy to (sh - 1 - ox)
            180 -> (sw - 1 - ox) to (sh - 1 - oy)
            270 -> (sw - 1 - oy) to ox
            else -> ox to oy
        }
        out[oy * ow + ox] = src[sy * step * rowStride + sx * step * pixStride]
    }
    return GrayFrame(ow, oh, out)
}

private fun GrayFrame.toBitmap(): Bitmap {
    val px = IntArray(width * height) { i ->
        val g = data[i].toInt() and 0xFF
        (0xFF shl 24) or (g shl 16) or (g shl 8) or g
    }
    return Bitmap.createBitmap(px, width, height, Bitmap.Config.ARGB_8888)
}

@Composable
fun CameraDartScreen(state: AppState, onBack: () -> Unit) {
    val ctx = LocalContext.current
    BackHandler(onBack = onBack)
    var hasPermission by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { hasPermission = it }
    LaunchedEffect(Unit) { if (!hasPermission) launcher.launch(Manifest.permission.CAMERA) }

    Column(Modifier.fillMaxSize().background(DartDarkBg)) {
        AppTopBar("Odczyt z aparatu (beta)", onBack)
        if (!hasPermission) {
            Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Aplikacja potrzebuje dostępu do aparatu, żeby widzieć tarczę. Obraz nie opuszcza telefonu.",
                    color = Color.White, fontSize = 15.sp)
                Spacer(Modifier.height(16.dp))
                Button(onClick = { launcher.launch(Manifest.permission.CAMERA) },
                    colors = ButtonDefaults.buttonColors(containerColor = DartGreen)) { Text("Zezwól na aparat") }
            }
        } else {
            CameraDartContent(state)
        }
    }
}

@Composable
private fun CameraDartContent(state: AppState) {
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var preview by remember { mutableStateOf<Bitmap?>(null) }
    var frameSize by remember { mutableStateOf(0 to 0) }
    var calibration by remember { mutableStateOf(CameraCalibrationStore.load(ctx)) }
    var calibrating by remember { mutableStateOf(calibration == null) }
    val tapped = remember { mutableStateListOf<Pair<Double, Double>>() }
    val detections = remember { mutableStateListOf<DartDetection>() }
    var status by remember { mutableStateOf("Uruchamiam aparat…") }
    var zoom by remember { mutableStateOf(0f) }
    var camera by remember { mutableStateOf<Camera?>(null) }

    // Wymiana danych z wątkiem analizy.
    val calibRef = remember { AtomicReference<List<Pair<Double, Double>>?>(null) }
    val resetFlag = remember { AtomicBoolean(false) }
    LaunchedEffect(calibration, calibrating) {
        calibRef.set(if (calibrating) null else calibration)
        resetFlag.set(true)
    }

    DisposableEffect(lifecycleOwner) {
        val executor = Executors.newSingleThreadExecutor()
        val main = ContextCompat.getMainExecutor(ctx)
        val providerFuture = ProcessCameraProvider.getInstance(ctx)
        var detector: DartDetector? = null
        var detectorCalib: List<Pair<Double, Double>>? = null
        var frameNo = 0

        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(ResolutionStrategy(android.util.Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                    .build()
            )
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
        analysis.setAnalyzer(executor) { image ->
            val frame = try { image.toUprightGray() } finally { image.close() }
            frameNo++
            val cal = calibRef.get()
            if (cal == null) {
                detector = null; detectorCalib = null
            } else if (detector == null || detectorCalib != cal || detector!!.width != frame.width || detector!!.height != frame.height) {
                val pts = cal.map { doubleArrayOf(it.first * frame.width, it.second * frame.height) }.toTypedArray()
                detector = try { DartDetector(frame.width, frame.height, BoardCalibration(pts)) } catch (_: Exception) { null }
                detectorCalib = cal
            }
            if (resetFlag.getAndSet(false)) detector?.resetReference()
            val det = detector?.feed(frame.data)
            val cleared = detector?.turnCleared == true
            if (cleared) detector?.turnCleared = false
            val st = when {
                cal == null -> null
                detector?.state == DartDetector.State.MOVING -> "Ruch w kadrze…"
                else -> "Czekam na rzut"
            }
            val bmp = if (frameNo % 2 == 0 || det != null) frame.toBitmap() else null
            main.execute {
                if (bmp != null) preview = bmp
                frameSize = frame.width to frame.height
                if (st != null) status = st
                if (cleared) {
                    detections.clear()
                    status = "Tarcza pusta – nowa kolejka"
                }
                if (det != null) {
                    if (detections.size >= 3) detections.clear()
                    detections.add(det)
                    status = "Wykryto: ${det.dart.label()}"
                    if (state.settings.vibration) Haptics.tap(ctx)
                }
            }
        }

        providerFuture.addListener({
            val provider = providerFuture.get()
            provider.unbindAll()
            camera = try {
                provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, analysis)
            } catch (e: Exception) {
                status = "Nie udało się uruchomić aparatu: ${e.message}"; null
            }
        }, main)

        onDispose {
            try { providerFuture.get().unbindAll() } catch (_: Exception) {}
            executor.shutdown()
        }
    }

    Column(Modifier.fillMaxSize()) {
        // Podgląd z nałożoną siatką.
        Box(Modifier.fillMaxWidth().weight(1f).background(Color.Black)) {
            val bmp = preview
            if (bmp != null) {
                Image(bmp.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            }
            val (fw, fh) = frameSize
            Canvas(
                Modifier.fillMaxSize().pointerInput(calibrating, fw, fh) {
                    detectTapGestures { pos ->
                        if (!calibrating || fw == 0 || tapped.size >= 4) return@detectTapGestures
                        val scale = minOf(size.width / fw.toFloat(), size.height / fh.toFloat())
                        val ox = (size.width - fw * scale) / 2; val oy = (size.height - fh * scale) / 2
                        val nx = ((pos.x - ox) / scale / fw).toDouble(); val ny = ((pos.y - oy) / scale / fh).toDouble()
                        if (nx in 0.0..1.0 && ny in 0.0..1.0) tapped.add(nx to ny)
                    }
                }
            ) {
                if (fw == 0) return@Canvas
                val scale = minOf(size.width / fw, size.height / fh)
                val ox = (size.width - fw * scale) / 2; val oy = (size.height - fh * scale) / 2
                fun toScreen(nx: Double, ny: Double) = Offset(ox + (nx * fw).toFloat() * scale, oy + (ny * fh).toFloat() * scale)

                tapped.forEachIndexed { i, p ->
                    drawCircle(DartOrange, 10f, toScreen(p.first, p.second))
                    drawCircle(Color.White, 10f, toScreen(p.first, p.second), style = Stroke(2f))
                }
                val cal = if (calibrating) null else calibration
                if (cal != null) {
                    val pts = cal.map { doubleArrayOf(it.first * fw, it.second * fh) }.toTypedArray()
                    val bc = try { BoardCalibration(pts) } catch (_: Exception) { null }
                    if (bc != null) {
                        fun boardPt(x: Double, y: Double): Offset {
                            val p = bc.boardToImage.map(x, y)
                            return toScreen(p[0] / fw, p[1] / fh)
                        }
                        val green = DartGreen.copy(alpha = 0.8f)
                        listOf(BoardGeometry.BULL_IN, BoardGeometry.BULL_OUT, BoardGeometry.TREBLE_IN,
                            BoardGeometry.TREBLE_OUT, BoardGeometry.DOUBLE_IN, BoardGeometry.DOUBLE_OUT).forEach { r ->
                            val path = Path()
                            for (k in 0..72) {
                                val a = Math.toRadians(k * 5.0)
                                val o = boardPt(r * sin(a), -r * cos(a))
                                if (k == 0) path.moveTo(o.x, o.y) else path.lineTo(o.x, o.y)
                            }
                            drawPath(path, green, style = Stroke(2f))
                        }
                        for (i in 0 until 20) {
                            val a = Math.toRadians(i * 18.0 - 9.0)
                            drawLine(green, boardPt(BoardGeometry.BULL_OUT * sin(a), -BoardGeometry.BULL_OUT * cos(a)),
                                boardPt(BoardGeometry.DOUBLE_OUT * sin(a), -BoardGeometry.DOUBLE_OUT * cos(a)), 1.5f)
                        }
                    }
                    detections.forEach { d ->
                        val o = toScreen(d.tipX / fw, d.tipY / fh)
                        drawCircle(DartRed, 9f, o)
                        drawCircle(Color.White, 9f, o, style = Stroke(2f))
                    }
                }
            }
        }

        // Panel sterowania.
        Column(Modifier.fillMaxWidth().padding(12.dp)) {
            if (calibrating) {
                val n = tapped.size
                Text(
                    if (n < 4) "Kalibracja ${n + 1}/4: dotknij zewnętrznej krawędzi podwójnego pola na środku pola ${BoardGeometry.CALIBRATION_NAMES[n]}"
                    else "Gotowe. Zapisz kalibrację albo zacznij od nowa.",
                    color = Color.White, fontSize = 14.sp
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { if (tapped.isNotEmpty()) tapped.removeAt(tapped.size - 1) }) { Text("Cofnij punkt") }
                    Button(
                        onClick = {
                            val pts = tapped.toList()
                            CameraCalibrationStore.save(ctx, pts)
                            calibration = pts
                            calibrating = false
                            tapped.clear()
                            detections.clear()
                        },
                        enabled = tapped.size == 4,
                        colors = ButtonDefaults.buttonColors(containerColor = DartGreen)
                    ) { Text("Zapisz") }
                    if (calibration != null) TextButton(onClick = { calibrating = false; tapped.clear() }) { Text("Anuluj") }
                }
            } else {
                Text(status, color = DartGreen, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    repeat(3) { i ->
                        val d = detections.getOrNull(i)
                        Surface(shape = RoundedCornerShape(6.dp), color = DartCardBg, modifier = Modifier.width(64.dp).height(40.dp)) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(d?.dart?.label() ?: "", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                    Spacer(Modifier.width(6.dp))
                    Text("= ${detections.sumOf { it.dart.value }}", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { detections.clear(); resetFlag.set(true); status = "Czekam na rzut" },
                        colors = ButtonDefaults.buttonColors(containerColor = DartGreen)) { Text("Nowa kolejka") }
                    OutlinedButton(onClick = { calibrating = true; tapped.clear() }) { Text("Kalibruj") }
                }
            }
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Zoom", color = DartSubtle, fontSize = 13.sp)
                Slider(
                    value = zoom,
                    onValueChange = { zoom = it; camera?.cameraControl?.setLinearZoom(it) },
                    modifier = Modifier.weight(1f).padding(start = 8.dp),
                    colors = SliderDefaults.colors(thumbColor = DartGreen, activeTrackColor = DartGreen)
                )
            }
            Text(
                "Ustaw telefon na stałe (statyw/uchwyt), najlepiej lekko z boku lub z dołu tarczy, przy równym świetle. " +
                    "Po zmianie położenia telefonu lub zoomu zrób kalibrację od nowa. Wyjmuj lotki dopiero po zakończeniu kolejki.",
                color = DartSubtle, fontSize = 11.sp
            )
        }
    }
}
