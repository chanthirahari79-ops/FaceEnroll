package com.example.faceenroll

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import android.os.SystemClock
import androidx.camera.core.ImageAnalysis
import androidx.camera.mlkit.vision.MlKitAnalyzer
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import kotlin.math.abs
import kotlin.math.hypot
import kotlinx.coroutines.*
import org.json.JSONObject
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

const val NOTICE_VERSION = "v1"
const val MIN_SAMPLES = 5
const val MAX_SAMPLES = 10

/**
 * One guided capture. Angles are in degrees (ML Kit): yaw = turn left/right (we use |yaw|),
 * pitch = up/down (positive = looking up).
 */
data class Step(
    val prompt: String,
    val yaw: ClosedFloatingPointRange<Float>,
    val pitch: ClosedFloatingPointRange<Float>,
    val oppositeSide: Boolean = false,
    val needsSmile: Boolean = false,
    val cue: String = "", // caption for steps where the head does not move
)

// 7 useful photos, not dozens of similar ones. No full profiles (max ~25°).
val STEPS = listOf(
    Step("Look straight at the camera, both eyes visible", 0f..10f, -10f..10f, cue = "Look straight at the camera"),
    Step("Turn slightly to one side (about 15–20°), both eyes visible", 12f..25f, -10f..10f),
    Step("Now turn slightly to the other side (about 15–20°)", 12f..25f, -10f..10f, oppositeSide = true),
    Step("Look slightly up (about 10–15°)", 0f..10f, 8f..20f),
    Step("Look slightly down (about 10–15°)", 0f..10f, -20f..-8f),
    Step("Look straight with one gentle smile", 0f..10f, -10f..10f, needsSmile = true),
    Step("Look straight in your normal room lighting (glasses/cap if you wear them, no glare, eyes uncovered)", 0f..10f, -10f..10f, cue = "Look straight · even light, eyes uncovered"),
)
val TARGET = STEPS.size
const val TIPS = "Copy the glowing head: same size, same spot. Keep the white dots inside the green zones. Even light on your face (face a window or lamp), no filters, no blur, eyes uncovered."

enum class Screen { PAIR, HOME, CAPTURE, RESULT }
data class Sample(val key: String, val file: File, val state: String, val note: String = "")

class VM(app: Application) : AndroidViewModel(app) {
    private val store = Store(app)
    private val api = Api(store)
    private val dir = File(app.noBackupFilesDir, "samples").apply { mkdirs() } // app-private, excluded from backup

    var screen by mutableStateOf(if (store.credential != null) Screen.HOME else Screen.PAIR)
    var msg by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false)
    var enrollmentId by mutableStateOf<String?>(null)
    val samples = mutableStateListOf<Sample>()
    var result by mutableStateOf<JSONObject?>(null)
    val accepted get() = samples.count { it.state == "accepted" }

    // Optional test export: copies live in the app cache (excluded from backup) until deleted or the next enrollment starts.
    private val copiesDir = File(app.cacheDir, "photo_copies").apply { mkdirs() }
    private val shareDir = File(app.cacheDir, "share").apply { mkdirs() }
    var keepCopies by mutableStateOf(false)
    var copyCount by mutableIntStateOf(copiesDir.listFiles()?.size ?: 0)

    init { purge() }
    private fun purge() { dir.listFiles()?.forEach { it.delete() } }

    fun clearCopies() {
        copiesDir.listFiles()?.forEach { it.delete() }
        shareDir.listFiles()?.forEach { it.delete() }
        synchronized(copied) { copied.clear() }
        copyCount = 0
    }

    /** Offline mode: no server. Photos are only saved on this phone and shared as a ZIP. */
    var offline by mutableStateOf(false)
    private val copied = mutableSetOf<String>() // sample keys already copied, so retries don't duplicate

    @Synchronized
    private fun keepCopy(key: String, f: File) {
        if (!copied.add(key) || !f.exists()) return
        val n = (copiesDir.listFiles()?.size ?: 0) + 1
        f.copyTo(File(copiesDir, "photo_%02d.jpg".format(n)), overwrite = true)
        copyCount = n
    }

    private fun home() = if (store.credential != null) Screen.HOME else Screen.PAIR

    /** Capture without any server: used when the server can't be reached or the device isn't paired yet. */
    fun startOffline() {
        clearCopies(); samples.clear(); result = null
        enrollmentId = null; offline = true; screen = Screen.CAPTURE
    }

    /** Zips the kept copies and hands the ZIP to [onReady] on the main thread. */
    fun exportZip(onReady: (File) -> Unit) = run {
        val files = copiesDir.listFiles()?.sortedBy { it.name }.orEmpty()
        if (files.isEmpty()) { msg = "No saved photos yet. Turn on \"Keep copies for testing\" before capturing."; return@run }
        shareDir.listFiles()?.forEach { it.delete() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val zip = File(shareDir, "faceenroll_photos_$stamp.zip")
        ZipOutputStream(zip.outputStream().buffered()).use { z ->
            files.forEach { f -> z.putNextEntry(ZipEntry(f.name)); f.inputStream().use { it.copyTo(z) }; z.closeEntry() }
        }
        withContext(Dispatchers.Main) { onReady(zip) }
    }

    private fun run(block: suspend () -> Unit) = viewModelScope.launch {
        busy = true
        try { withContext(Dispatchers.IO) { block() } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { msg = e.message ?: "Unexpected error" }
        finally { busy = false }
    }

    fun pair(raw: String) = run {
        val j = JSONObject(raw) // QR: {"u":"https://host:8443","t":"one-time-token","p":"sha256-cert-fingerprint"}
        store.baseUrl = j.getString("u"); store.pin = j.getString("p")
        store.credential = api.completePairing(j.getString("t")).getString("device_credential")
        screen = Screen.HOME
    }

    fun unpair() { store.clear(); purge(); clearCopies(); samples.clear(); enrollmentId = null; screen = Screen.PAIR }

    fun start(name: String) = run {
        val r = try { api.createEnrollment(name.trim(), NOTICE_VERSION) }
        catch (e: java.io.IOException) { // connection failed: keep going offline so the photos are not lost
            startOffline()
            msg = "Could not reach the server (${e.message}). Capturing offline: photos are saved on this phone and can be shared as a ZIP."
            return@run
        }
        clearCopies() // copies only ever hold the current enrollment's photos
        samples.clear(); result = null; offline = false
        enrollmentId = r.getString("enrollment_id"); screen = Screen.CAPTURE
    }

    fun newFile() = File(dir, "${UUID.randomUUID()}.jpg")

    fun addSample(f: File) {
        if (samples.size >= MAX_SAMPLES) { f.delete(); return }
        val s = Sample(UUID.randomUUID().toString(), f, if (offline) "saved" else "uploading", if (offline) "saved on this phone" else "")
        samples.add(s); val i = samples.lastIndex
        // Copy first (off the main thread), then upload: send() deletes the original once the server answers.
        viewModelScope.launch(Dispatchers.IO) {
            if (keepCopies || offline) runCatching { keepCopy(s.key, f) }.onFailure { msg = "Could not keep a copy: ${it.message}" }
            if (!offline) send(i)
        }
    }

    fun send(i: Int) = viewModelScope.launch(Dispatchers.IO) {
        val s = samples[i]; samples[i] = s.copy(state = "uploading", note = "")
        try {
            val r = api.upload(enrollmentId!!, s.file, s.key)
            val ok = r.optString("status") == "accepted"
            samples[i] = s.copy(state = if (ok) "accepted" else "rejected", note = r.optString("message", r.optString("reason_code")))
            s.file.delete() // server has processed it; keep no copy on the phone
        } catch (e: Exception) {
            // Upload failed (e.g. no connection): keep a local copy so the photo can still be shared as a ZIP.
            runCatching { keepCopy(s.key, s.file) }
            samples[i] = s.copy(state = "pending", note = (e.message ?: "Network error") + " – saved on this phone, tap retry")
        }
    }

    fun finalizeEnrollment() = run {
        val id = enrollmentId!!
        api.finalize(id); screen = Screen.RESULT
        repeat(30) {
            val r = api.status(id); result = r
            if (r.optString("state") in setOf("active", "failed") && (r.optBoolean("recognition_ready") || r.optString("state") == "failed")) return@run
            delay(2000)
        }
        msg = "Still processing. Check again later."
    }

    fun refresh() = run { result = api.status(enrollmentId!!) }

    fun cancel() = run {
        enrollmentId?.let { runCatching { api.cancel(it) } }
        purge(); samples.clear(); enrollmentId = null; offline = false; screen = home() // kept copies (if any) stay shareable
    }

    fun done() { purge(); samples.clear(); enrollmentId = null; result = null; offline = false; screen = home() }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setContent { MaterialTheme { Surface(Modifier.fillMaxSize()) { App() } } }
    }
}

@Composable
fun App(vm: VM = viewModel()) {
    Column(Modifier.fillMaxSize().systemBarsPadding().padding(16.dp)) {
        vm.msg?.let {
            AlertDialog(onDismissRequest = { vm.msg = null }, confirmButton = { TextButton({ vm.msg = null }) { Text("OK") } }, text = { Text(it) })
        }
        if (vm.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        when (vm.screen) {
            Screen.PAIR -> PairScreen(vm)
            Screen.HOME -> HomeScreen(vm)
            Screen.CAPTURE -> CaptureScreen(vm)
            Screen.RESULT -> ResultScreen(vm)
        }
    }
}

@Composable
fun PairScreen(vm: VM) {
    val ctx = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Pair with server", style = MaterialTheme.typography.headlineSmall)
        Text("Ask the administrator to approve this device and show the one-time pairing QR code.")
        Button(onClick = {
            val opts = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
            GmsBarcodeScanning.getClient(ctx, opts).startScan()
                .addOnSuccessListener { it.rawValue?.let(vm::pair) }
                .addOnFailureListener { vm.msg = "Scan failed: ${it.message}" }
        }) { Text("Scan pairing QR") }
        OutlinedButton(onClick = vm::startOffline) { Text("No server? Capture photos offline") }
        ExportRow(vm)
    }
}

@Composable
fun HomeScreen(vm: VM) {
    var name by remember { mutableStateOf("") }
    var consent by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("New enrollment", style = MaterialTheme.typography.headlineSmall)
        OutlinedTextField(name, { name = it }, label = { Text("Display name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(consent, { consent = it })
            Text("Participant is an adult volunteer and has agreed to the enrollment notice ($NOTICE_VERSION). Photos are used only to create recognition templates.")
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(vm.keepCopies, { vm.keepCopies = it })
            Text("Keep copies for testing. Photos stay on this phone (app storage) until you delete them or start a new enrollment.")
        }
        Button(onClick = { vm.start(name) }, enabled = consent && name.isNotBlank() && !vm.busy) { Text("Start enrollment") }
        ExportRow(vm)
        TextButton(onClick = vm::unpair) { Text("Unpair this device") }
    }
}

/** Share / delete the kept test copies. Only visible while copies exist. */
@Composable
fun ExportRow(vm: VM) {
    val ctx = LocalContext.current
    if (vm.copyCount == 0) return
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Button(onClick = { vm.exportZip { shareZip(ctx, it) } }, enabled = !vm.busy) { Text("Share ZIP (${vm.copyCount})") }
        OutlinedButton(onClick = vm::clearCopies) { Text("Delete copies") }
    }
}

fun shareZip(ctx: Context, zip: File) {
    val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", zip)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "application/zip"
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    ctx.startActivity(Intent.createChooser(send, "Share photos ZIP"))
}

/** Per-frame result of each criterion, shown as a checklist under the camera. */
data class Checks(
    val face: Boolean = false, val single: Boolean = false, val centered: Boolean = false, val dist: Boolean = false,
    val pose: Boolean = false, val eyes: Boolean = false, val smile: Boolean = false,
)

class Guide {
    var hint by mutableStateOf("Place your face inside the circle")
    var ok by mutableStateOf(false)
    var progress by mutableFloatStateOf(0f)
    var checks by mutableStateOf(Checks())
    var distance by mutableIntStateOf(0)          // -1 too far, 0 ok, 1 too close
    var hasFace by mutableStateOf(false)
    var fx by mutableFloatStateOf(0f); var fy by mutableFloatStateOf(0f) // detected face centre (view pixels)
    var yaw by mutableFloatStateOf(0f); var pitch by mutableFloatStateOf(0f) // live head angles, drawn by the Turn/Tilt meters
    var goodSince = 0L; var lockUntil = 0L; var side = 0
}

const val HOLD_MS = 500L
const val COOLDOWN_MS = 2500L

/** Returns a coaching message, or null when the face is correctly placed for this step. */
private fun check(faces: List<Face>, w: Float, h: Float, step: Int, g: Guide): String? {
    val s = STEPS[step]
    if (faces.size != 1) {
        g.hasFace = false; g.distance = 0
        g.checks = Checks(face = faces.isNotEmpty(), single = faces.size <= 1)
        return if (faces.isEmpty()) "Place your face inside the circle" else "Only one person in view"
    }
    val f = faces[0]; val b = f.boundingBox
    val cx = w / 2; val cy = h * 0.45f; val r = w * 0.36f
    g.hasFace = true; g.fx = b.exactCenterX(); g.fy = b.exactCenterY()
    // Tolerances are deliberately loose: the server finds and aligns the face, so the phone only needs a roughly framed face.
    // Turning or tilting moves the detected face box, so those steps get extra room to stay centred.
    val moves = s.yaw.start > 0f || s.pitch.start > 5f || s.pitch.endInclusive < -5f
    val centered = hypot(b.exactCenterX() - cx, b.exactCenterY() - cy) <= (if (moves) 0.65f else 0.40f) * r
    val ratio = b.height() / (2 * r)
    g.distance = if (ratio < 0.50f) -1 else if (ratio > 1.10f) 1 else 0
    val y = f.headEulerAngleY; val x = f.headEulerAngleX; g.yaw = y; g.pitch = x
    val yawOk = abs(y) in s.yaw && (!s.oppositeSide || y * g.side < 0)
    val pitchOk = x in s.pitch
    val eyesOk = (f.leftEyeOpenProbability ?: 1f) >= 0.4f && (f.rightEyeOpenProbability ?: 1f) >= 0.4f
    val smileOk = !s.needsSmile || (f.smilingProbability ?: 0f) >= 0.6f
    g.checks = Checks(true, true, centered, g.distance == 0, yawOk && pitchOk, eyesOk, smileOk)
    return when {
        !centered -> "Center your face in the circle"
        g.distance < 0 -> "Move closer"
        g.distance > 0 -> "Move back"
        !yawOk -> yawHint(y, s, g)
        !pitchOk -> if (x < s.pitch.start) "Look up a little" else "Look down a little"
        !eyesOk -> "Keep both eyes open and visible"
        !smileOk -> "Give one gentle smile"
        else -> null
    }
}

private fun yawHint(y: Float, s: Step, g: Guide): String {
    val a = abs(y)
    return when {
        s.oppositeSide && y * g.side >= 0 -> "Turn to the other side"
        a < s.yaw.start -> "Turn a little more"
        s.yaw.start == 0f -> "Face the camera straight"
        else -> "Turn back a little"
    }
}

@Composable
fun GuideOverlay(g: Guide, modifier: Modifier) {
    Canvas(modifier.graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)) {
        val c = Offset(size.width / 2, size.height * 0.45f); val r = size.width * 0.36f
        drawRect(Color(0x99000000))
        drawCircle(Color.Black, r, c, blendMode = BlendMode.Clear)
        drawCircle(if (g.ok) Color(0xFF2E7D32) else Color.White, r, c, style = Stroke(6f))
        drawLine(Color(0x66FFFFFF), Offset(c.x, c.y - r), Offset(c.x, c.y + r), 2f)                                   // centre line
        drawLine(Color(0x66FFFFFF), Offset(c.x - r * 0.6f, c.y - r * 0.15f), Offset(c.x + r * 0.6f, c.y - r * 0.15f), 2f) // eye line
        if (g.progress > 0f) drawArc(Color(0xFF66BB6A), -90f, 360f * g.progress, false,
            Offset(c.x - r - 14, c.y - r - 14), Size(2 * (r + 14), 2 * (r + 14)), style = Stroke(10f, cap = StrokeCap.Round))
    }
}

@Composable
fun CaptureScreen(vm: VM) {
    val ctx = LocalContext.current
    var granted by remember { mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    LaunchedEffect(Unit) { if (!granted) launcher.launch(Manifest.permission.CAMERA) }
    if (!granted) { Text("Camera permission is required."); return }

    val owner = LocalLifecycleOwner.current
    val main = remember { ContextCompat.getMainExecutor(ctx) }
    var front by remember { mutableStateOf(true) }
    var showGuide by remember { mutableStateOf(true) }
    var pv by remember { mutableStateOf<PreviewView?>(null) }
    val g = remember { Guide() }
    val detector = remember { FaceDetection.getClient(FaceDetectorOptions.Builder()
        .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
        .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL) // eyes-open + smile probabilities
        .build()) }
    val controller = remember {
        LifecycleCameraController(ctx).apply {
            setEnabledUseCases(CameraController.IMAGE_CAPTURE or CameraController.IMAGE_ANALYSIS)
            imageCaptureMode = ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
        }
    }

    fun shoot() {
        val f = vm.newFile()
        controller.takePicture(ImageCapture.OutputFileOptions.Builder(f).build(), main, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(o: ImageCapture.OutputFileResults) = vm.addSample(f)
            override fun onError(e: ImageCaptureException) { f.delete(); vm.msg = "Capture failed: ${e.message}" }
        })
    }

    LaunchedEffect(front) {
        controller.cameraSelector = if (front) androidx.camera.core.CameraSelector.DEFAULT_FRONT_CAMERA
        else androidx.camera.core.CameraSelector.DEFAULT_BACK_CAMERA
    }
    DisposableEffect(owner) {
        controller.setImageAnalysisAnalyzer(main, MlKitAnalyzer(listOf(detector), ImageAnalysis.COORDINATE_SYSTEM_VIEW_REFERENCED, main) { res ->
            val view = pv
            val step = vm.samples.count { it.state != "rejected" }
            val now = SystemClock.elapsedRealtime()
            if (view == null || view.width == 0) return@MlKitAnalyzer
            if (step >= TARGET) { g.ok = false; g.progress = 0f; g.hint = if (vm.offline) "All photos taken. Tap Done, then Share ZIP." else "All photos taken. Tap Finalize."; return@MlKitAnalyzer }
            if (now < g.lockUntil) { g.ok = false; g.progress = 0f; g.hint = "Captured. Get ready for the next one…"; return@MlKitAnalyzer }
            val msg = check(res.getValue(detector) ?: emptyList(), view.width.toFloat(), view.height.toFloat(), step, g)
            if (msg != null) { g.ok = false; g.goodSince = 0L; g.progress = 0f; g.hint = msg; return@MlKitAnalyzer }
            g.ok = true; g.hint = "Hold still…"
            if (g.goodSince == 0L) g.goodSince = now
            g.progress = ((now - g.goodSince) / HOLD_MS.toFloat()).coerceAtMost(1f)
            if (now - g.goodSince >= HOLD_MS) {
                if (step == 1) g.side = if (g.yaw >= 0) 1 else -1
                g.goodSince = 0L; g.progress = 0f; g.lockUntil = now + COOLDOWN_MS
                shoot()
            }
        })
        controller.bindToLifecycle(owner)
        onDispose { controller.clearImageAnalysisAnalyzer(); controller.unbind(); detector.close() }
    }

    val step = vm.samples.count { it.state != "rejected" }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        StepDots(step, TARGET)
        Text("Photo ${(step + 1).coerceAtMost(TARGET)} of $TARGET ·${STEPS[step.coerceAtMost(TARGET - 1)].prompt}", style = MaterialTheme.typography.titleSmall)
        Text(if (vm.offline) "Offline: photos are saved on this phone only. Tap Done, then Share ZIP. $TIPS" else TIPS, style = MaterialTheme.typography.bodySmall)
        Box(Modifier.fillMaxWidth().aspectRatio(3f / 4f).clipToBounds()) {
            AndroidView(
                factory = { PreviewView(it).apply {
                    implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                    scaleType = PreviewView.ScaleType.FILL_CENTER
                    this.controller = controller; pv = this
                } },
                modifier = Modifier.fillMaxSize()
            )
            GuideOverlay(g, Modifier.fillMaxSize())
            if (showGuide && step < TARGET) HologramGuide(step, g, Modifier.fillMaxSize())
            Text(g.hint, color = Color.White, style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp))
        }
        val c = g.checks
        fun mark(ok: Boolean, label: String) = (if (ok) "✓ " else "○ ") + label
        Text(listOfNotNull(
            mark(c.face && c.single, "One face"), mark(c.centered, "Centered"), mark(c.dist, "Distance"),
            mark(c.pose, "Head pose"), mark(c.eyes, "Eyes open"),
            if (STEPS[step.coerceAtMost(TARGET - 1)].needsSmile) mark(c.smile, "Smile") else null,
        ).joinToString("   "), style = MaterialTheme.typography.bodySmall)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { front = !front }) { Text("Flip") }
            OutlinedButton(onClick = { showGuide = !showGuide }) { Text(if (showGuide) "Hide guide" else "Show guide") }
            if (!vm.offline) Button(onClick = vm::finalizeEnrollment, enabled = vm.accepted >= MIN_SAMPLES && !vm.busy) { Text("Finalize") }
            OutlinedButton(onClick = vm::cancel) { Text(if (vm.offline) "Done" else "Cancel") }
        }
        ExportRow(vm)
        LazyColumn(Modifier.weight(1f)) {
            itemsIndexed(vm.samples) { i, s ->
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("#${i + 1} ${s.state}${if (s.note.isNotEmpty()) " – ${s.note}" else ""}", Modifier.weight(1f))
                    if (s.state == "pending") TextButton({ vm.send(i) }) { Text("Retry") }
                }
            }
        }
    }
}

@Composable
fun ResultScreen(vm: VM) {
    val r = vm.result
    val state = r?.optString("state") ?: "processing"
    val ready = r?.optBoolean("recognition_ready") ?: false
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Enrollment status", style = MaterialTheme.typography.headlineSmall)
        Text("Upload received: yes")
        Text("Samples accepted: ${vm.accepted}")
        Text("Enrollment active: ${if (state == "active") "yes" else state}")
        Text("Recognition ready: ${if (ready) "yes" else "not yet"}")
        r?.optString("message")?.takeIf { it.isNotEmpty() }?.let { Text(it) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = vm::refresh) { Text("Refresh") }
            Button(onClick = vm::done) { Text("Done") }
        }
        ExportRow(vm)
    }
}