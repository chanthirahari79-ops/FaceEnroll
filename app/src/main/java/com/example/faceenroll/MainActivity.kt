package com.example.faceenroll

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.mlkit.vision.MlKitAnalyzer
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs
import kotlin.math.hypot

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
val SHORT = listOf("Look straight ahead", "Turn slightly to one side", "Turn to the other side", "Look up a little",
    "Look down a little", "Smile gently", "Straight, normal room light")
val LABELS = listOf("Straight", "Turn", "Other side", "Up", "Down", "Smile", "Room light")

object C {
    val Teal = Color(0xFF0B6E78); val TealLight = Color(0xFFDFF1F3); val Bg = Color(0xFFF4F6FA)
    val Ink = Color(0xFF111827); val Muted = Color(0xFF566070); val Line = Color(0xFFE2E6EC)
    val Green = Color(0xFF1F7A4D); val GreenBg = Color(0xFFE1F3E8); val Red = Color(0xFFB3261E)
    val Amber = Color(0xFF7A4A00); val AmberBg = Color(0xFFFFF1E0)
    val Dark = Color(0xFF0B1016); val Panel = Color(0xFF141C25); val Cyan = Color(0xFF4DD0E1)
    val Mint = Color(0xFF69F0AE); val Warn = Color(0xFFFFB74D); val DarkMuted = Color(0xFF9AA7B4)
}

enum class Screen { PAIR, HOME, CAPTURE, RESULT, SAVED }
data class Sample(val key: String, val file: File, val state: String, val note: String = "")

class VM(app: Application) : AndroidViewModel(app) {
    private val store = Store(app)
    private val api = Api(store)
    private val dir = File(app.noBackupFilesDir, "samples").apply { mkdirs() } // app-private, excluded from backup

    var screen by mutableStateOf(if (store.credential != null) Screen.HOME else Screen.PAIR)
    var msg by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false)
    var enrollmentId by mutableStateOf<String?>(null)
    var displayName by mutableStateOf("")
    val samples = mutableStateListOf<Sample>()
    var result by mutableStateOf<JSONObject?>(null)
    val accepted get() = samples.count { it.state == "accepted" }

    // Optional test export: copies live in the app cache (excluded from backup) until deleted or the next enrollment starts.
    private val copiesDir = File(app.cacheDir, "photo_copies").apply { mkdirs() }
    private val shareDir = File(app.cacheDir, "share").apply { mkdirs() }
    var keepCopies by mutableStateOf(true)
    var copyCount by mutableIntStateOf(copiesDir.listFiles()?.size ?: 0)

    init { purge() }
    private fun purge() { dir.listFiles()?.forEach { it.delete() } }

    fun copyFiles(): List<File> = copiesDir.listFiles()?.sortedBy { it.name }.orEmpty()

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

    fun openSaved() { if (copyCount > 0) screen = Screen.SAVED }
    fun leaveSaved() { offline = false; screen = home() }
    fun deleteSaved() { clearCopies(); leaveSaved() }

    /** Offline capture finished: show the saved photos (or go home when nothing was kept). */
    fun finishOffline() {
        purge(); samples.clear(); enrollmentId = null
        if (copyCount > 0) screen = Screen.SAVED else { offline = false; screen = home() }
    }

    /** Zips the kept copies and hands the ZIP to [onReady] on the main thread. */
    fun exportZip(onReady: (File) -> Unit) = run {
        val files = copyFiles()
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
        val j = try { JSONObject(raw).also { it.getString("u"); it.getString("t"); it.getString("p") } }
        catch (e: Exception) { msg = "That is not a FaceEnroll pairing QR code. Ask the administrator for a new one."; return@run }
        if (!j.getString("u").startsWith("https://")) { msg = "The pairing code uses an insecure address and was rejected."; return@run }
        store.baseUrl = j.getString("u"); store.pin = j.getString("p")
        try { store.credential = api.completePairing(j.getString("t")).getString("device_credential") }
        catch (e: Exception) { store.clear(); throw e } // do not keep a half-finished pairing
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
        samples.clear(); result = null; offline = false; displayName = name.trim()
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
        msg = "Still processing. Tap Refresh to check again."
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
        val scheme = lightColorScheme(primary = C.Teal, onPrimary = Color.White, secondary = C.Teal,
            background = C.Bg, surface = Color.White, onSurface = C.Ink, outline = C.Line)
        setContent { MaterialTheme(colorScheme = scheme) { Surface(Modifier.fillMaxSize()) { App() } } }
    }
}

@Composable
fun App(vm: VM = viewModel()) {
    val dark = vm.screen == Screen.CAPTURE
    Column(Modifier.fillMaxSize().background(if (dark) C.Dark else C.Bg).systemBarsPadding()) {
        vm.msg?.let {
            AlertDialog(onDismissRequest = { vm.msg = null }, confirmButton = { TextButton({ vm.msg = null }) { Text("OK") } }, text = { Text(it) })
        }
        if (vm.busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = C.Teal)
        when (vm.screen) {
            Screen.PAIR -> PairScreen(vm)
            Screen.HOME -> HomeScreen(vm)
            Screen.CAPTURE -> CaptureScreen(vm)
            Screen.RESULT -> ResultScreen(vm)
            Screen.SAVED -> SavedScreen(vm)
        }
    }
}

// ---------- shared building blocks ----------

@Composable
fun Page(content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp), content = content)

@Composable
fun CardBox(modifier: Modifier = Modifier, bg: Color = Color.White, border: Color = C.Line, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(20.dp)
    Column(modifier.fillMaxWidth().background(bg, shape).border(1.dp, border, shape).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
}

@Composable
fun PrimaryBtn(text: String, enabled: Boolean = true, onClick: () -> Unit) =
    Button(onClick, Modifier.fillMaxWidth().height(56.dp), enabled = enabled, shape = RoundedCornerShape(18.dp),
        colors = ButtonDefaults.buttonColors(containerColor = C.Teal, contentColor = Color.White, disabledContainerColor = Color(0xFFB9C9CC), disabledContentColor = Color.White)) {
        Text(text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
    }

@Composable
fun OutlineBtn(text: String, modifier: Modifier = Modifier.fillMaxWidth(), color: Color = C.Teal, onClick: () -> Unit) =
    OutlinedButton(onClick, modifier.height(56.dp), shape = RoundedCornerShape(18.dp), border = BorderStroke(1.5.dp, color),
        colors = ButtonDefaults.outlinedButtonColors(containerColor = Color.Transparent, contentColor = color)) {
        Text(text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
    }

@Composable
fun Title(text: String) = Text(text, fontSize = 30.sp, fontWeight = FontWeight.Bold, color = C.Ink)

@Composable
fun Body(text: String, modifier: Modifier = Modifier, align: TextAlign = TextAlign.Start) =
    Text(text, modifier, color = C.Muted, fontSize = 15.sp, lineHeight = 22.sp, textAlign = align)

@Composable
fun Brand() = Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    Box(Modifier.size(44.dp).background(C.Teal, RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) { Text("☺", color = Color.White, fontSize = 24.sp) }
    Text("FaceEnroll", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = C.Ink)
}

@Composable
fun SavedLink(vm: VM) {
    if (vm.copyCount > 0) TextButton(vm::openSaved, Modifier.fillMaxWidth()) {
        Text("Saved photos · ${vm.copyCount} on this phone", color = C.Teal, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun Confirm(title: String, text: String, ok: String, danger: Boolean = false, onOk: () -> Unit, onDismiss: () -> Unit) =
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) }, text = { Text(text) },
        confirmButton = { TextButton(onOk) { Text(ok, color = if (danger) C.Red else C.Teal, fontWeight = FontWeight.SemiBold) } },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } })

fun shareZip(ctx: Context, zip: File) {
    val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", zip)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "application/zip"
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    ctx.startActivity(Intent.createChooser(send, "Share photos ZIP"))
}

// ---------- pair ----------

@Composable
fun ScannerFrame(modifier: Modifier) {
    val tr = rememberInfiniteTransition(label = "scan")
    val sweep by tr.animateFloat(0.2f, 0.8f, infiniteRepeatable(tween(1800, easing = LinearEasing), RepeatMode.Reverse), label = "line")
    Box(modifier.background(C.Dark, RoundedCornerShape(28.dp))) {
        Canvas(Modifier.fillMaxSize()) {
            val w = size.width; val h = size.height
            val l = w * 0.25f; val r = w * 0.75f; val t = h * 0.12f; val b = h * 0.78f; val a = w * 0.10f; val sw = 6.dp.toPx()
            fun corner(x: Float, y: Float, dx: Float, dy: Float) {
                drawLine(C.Cyan, Offset(x, y), Offset(x + dx * a, y), sw, StrokeCap.Round)
                drawLine(C.Cyan, Offset(x, y), Offset(x, y + dy * a), sw, StrokeCap.Round)
            }
            corner(l, t, 1f, 1f); corner(r, t, -1f, 1f); corner(l, b, 1f, -1f); corner(r, b, -1f, -1f)
            val y = t + (b - t) * sweep
            drawLine(C.Cyan.copy(alpha = 0.7f), Offset(l + a * 0.3f, y), Offset(r - a * 0.3f, y), 3.dp.toPx(), StrokeCap.Round)
        }
        Text("Align the QR code inside the frame", Modifier.align(Alignment.BottomCenter).padding(bottom = 14.dp), color = C.DarkMuted, fontSize = 15.sp)
    }
}

@Composable
fun PairScreen(vm: VM) {
    val ctx = LocalContext.current
    fun scan() {
        val opts = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
        GmsBarcodeScanning.getClient(ctx, opts).startScan()
            .addOnSuccessListener { it.rawValue?.let(vm::pair) }
            .addOnFailureListener { vm.msg = "Scan failed: ${it.message}" }
    }
    Page {
        Brand()
        Spacer(Modifier.height(6.dp))
        Title("Pair with your server")
        Body("Ask the administrator to approve this device, then scan the one-time pairing QR code shown on the server.")
        ScannerFrame(Modifier.fillMaxWidth().height(250.dp).clip(RoundedCornerShape(28.dp)).clickable(enabled = !vm.busy) { scan() })
        PrimaryBtn("Scan pairing QR", enabled = !vm.busy) { scan() }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.weight(1f).height(1.dp).background(C.Line)); Body("or"); Box(Modifier.weight(1f).height(1.dp).background(C.Line))
        }
        OutlineBtn("No server? Capture photos offline") { vm.startOffline() }
        Body("Offline photos stay on this phone. Share them later as a ZIP.", Modifier.fillMaxWidth(), TextAlign.Center)
        SavedLink(vm)
        Box(Modifier.fillMaxWidth().height(1.dp).background(C.Line))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("🛡", fontSize = 20.sp)
            Body("Secure connection, pinned to your server's certificate. Cleartext traffic is disabled.")
        }
    }
}

// ---------- home ----------

@Composable
fun TipRow(glyph: String, title: String, body: String) = Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
    Box(Modifier.size(44.dp).background(C.TealLight, CircleShape), contentAlignment = Alignment.Center) { Text(glyph, fontSize = 20.sp) }
    Column { Text(title, fontWeight = FontWeight.SemiBold, color = C.Ink, fontSize = 16.sp); Body(body) }
}

@Composable
fun HomeScreen(vm: VM) {
    var name by rememberSaveable { mutableStateOf("") }
    var consent by rememberSaveable { mutableStateOf(false) }
    var confirmUnpair by remember { mutableStateOf(false) }
    if (confirmUnpair) Confirm("Unpair this device?", "You will need a new pairing QR code from the administrator. Saved test photos are deleted.",
        "Unpair", danger = true, onOk = { confirmUnpair = false; vm.unpair() }, onDismiss = { confirmUnpair = false })
    Page {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { Title("New enrollment") }
            Text("● Paired", color = C.Green, fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
                modifier = Modifier.background(C.GreenBg, RoundedCornerShape(50)).padding(horizontal = 12.dp, vertical = 8.dp))
        }
        Text("Display name", color = C.Muted, fontWeight = FontWeight.Medium)
        OutlinedTextField(name, { name = it.take(80) }, placeholder = { Text("Participant name") }, singleLine = true,
            shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth())
        CardBox {
            Row(verticalAlignment = Alignment.Top) {
                Checkbox(consent, { consent = it }, colors = CheckboxDefaults.colors(checkedColor = C.Teal))
                Text(buildAnnotatedString {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = C.Ink)) { append("Participant is an adult volunteer") }
                    append(" and has agreed to the enrollment notice ($NOTICE_VERSION). Photos are used only to create recognition templates.")
                }, Modifier.padding(top = 12.dp), color = C.Muted, lineHeight = 22.sp)
            }
        }
        CardBox {
            TipRow("☀", "Even light on the face", "Face a window or lamp. Avoid strong shadows.")
            TipRow("👁", "Eyes and face uncovered", "Glasses without glare are fine. No masks or filters.")
            TipRow("📷", "$TARGET guided photos", "Straight, slight turns, up, down, smile, room light.")
        }
        CardBox {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Keep copies for testing", fontWeight = FontWeight.SemiBold, color = C.Ink, fontSize = 16.sp)
                    Body("Saved on this phone. Share as a ZIP later.")
                }
                Switch(vm.keepCopies, { vm.keepCopies = it }, colors = SwitchDefaults.colors(checkedTrackColor = C.Teal))
            }
        }
        PrimaryBtn("Start enrollment", enabled = consent && name.isNotBlank() && !vm.busy) { vm.start(name) }
        SavedLink(vm)
        TextButton({ confirmUnpair = true }, Modifier.fillMaxWidth()) { Text("Unpair this device", color = C.Red, fontWeight = FontWeight.SemiBold) }
    }
}

// ---------- capture ----------

/** Per-frame result of each criterion, shown as chips under the camera. */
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
fun GlyphBtn(glyph: String, onClick: () -> Unit) =
    Box(Modifier.size(48.dp).clip(CircleShape).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        Text(glyph, color = Color.White, fontSize = 22.sp)
    }

@Composable
fun Chip(label: String, ok: Boolean) = Text((if (ok) "✓ " else "○ ") + label,
    color = if (ok) C.Mint else C.DarkMuted, fontSize = 15.sp, fontWeight = FontWeight.Medium,
    modifier = Modifier.background(if (ok) Color(0xFF123524) else Color(0xFF1B2530), RoundedCornerShape(50)).padding(horizontal = 14.dp, vertical = 8.dp))

/** One slot per photo: done / uploading / needs retry / current / to do. */
@Composable
fun RowScope.Slot(n: Int, s: Sample?, current: Boolean, onRetry: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    val done = s != null && (s.state == "accepted" || s.state == "saved")
    val pending = s?.state == "pending"
    val base = Modifier.weight(1f).aspectRatio(1f).clip(shape)
    val styled = when {
        done -> base.background(Color(0x1F69F0AE), shape).border(1.5.dp, Color(0xFF2E7D32), shape)
        pending -> base.background(Color(0x22FFB74D), shape).border(1.5.dp, C.Warn, shape).clickable(onClick = onRetry)
        current -> base.border(2.dp, C.Cyan, shape)
        s != null -> base.border(1.5.dp, C.Cyan.copy(alpha = 0.5f), shape)
        else -> base.drawBehind {
            drawRoundRect(C.DarkMuted.copy(alpha = 0.5f), cornerRadius = CornerRadius(12.dp.toPx()),
                style = Stroke(2f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 8f))))
        }
    }
    Box(styled, contentAlignment = Alignment.Center) {
        when {
            done -> Text("✓", color = C.Mint, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            pending -> Text("↻", color = C.Warn, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            s != null -> CircularProgressIndicator(Modifier.size(18.dp), color = C.Cyan, strokeWidth = 2.dp)
            else -> Text("$n", color = if (current) C.Cyan else C.DarkMuted, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CaptureScreen(vm: VM) {
    val ctx = LocalContext.current
    var granted by remember { mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    LaunchedEffect(Unit) { if (!granted) launcher.launch(Manifest.permission.CAMERA) }
    var confirmExit by remember { mutableStateOf(false) }
    val hasWork = vm.samples.isNotEmpty() || vm.copyCount > 0
    fun exit() { if (hasWork) confirmExit = true else vm.cancel() }
    BackHandler { exit() }
    if (confirmExit) Confirm("Leave capture?",
        if (vm.offline) "Photos taken so far stay saved on this phone." else "This cancels the enrollment and discards the photos taken so far.",
        "Leave", danger = true, onOk = { confirmExit = false; vm.cancel() }, onDismiss = { confirmExit = false })
    if (!granted) {
        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Camera access needed", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Text("FaceEnroll needs the camera to take the guided photos.", color = C.DarkMuted, textAlign = TextAlign.Center)
            PrimaryBtn("Allow camera") { launcher.launch(Manifest.permission.CAMERA) }
            OutlineBtn("Back", color = Color.White) { vm.cancel() }
        }
        return
    }

    val owner = LocalLifecycleOwner.current
    val haptic = LocalHapticFeedback.current
    val main = remember { ContextCompat.getMainExecutor(ctx) }
    var front by remember { mutableStateOf(true) }
    var showGuide by remember { mutableStateOf(true) }
    var flash by remember { mutableStateOf(false) }
    val flashAlpha by animateFloatAsState(if (flash) 0.55f else 0f, tween(150), label = "flash")
    LaunchedEffect(flash) { if (flash) { delay(130); flash = false } }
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
            override fun onImageSaved(o: ImageCapture.OutputFileResults) {
                flash = true; haptic.performHapticFeedback(HapticFeedbackType.LongPress); vm.addSample(f)
            }
            override fun onError(e: ImageCaptureException) { f.delete(); vm.msg = "Capture failed: ${e.message}" }
        })
    }

    LaunchedEffect(front) {
        controller.cameraSelector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
    }
    DisposableEffect(owner) {
        controller.setImageAnalysisAnalyzer(main, MlKitAnalyzer(listOf(detector), ImageAnalysis.COORDINATE_SYSTEM_VIEW_REFERENCED, main) { res ->
            val view = pv
            val step = vm.samples.count { it.state != "rejected" }
            val now = SystemClock.elapsedRealtime()
            if (view == null || view.width == 0) return@MlKitAnalyzer
            if (step >= TARGET) { g.ok = false; g.progress = 0f; g.hint = if (vm.offline) "All photos taken. Tap Done." else "All photos taken. Tap Finalize."; return@MlKitAnalyzer }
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
    val idx = step.coerceAtMost(TARGET - 1)
    val good = vm.samples.filter { it.state != "rejected" }
    val c = g.checks
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            GlyphBtn("✕") { exit() }
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(if (step >= TARGET) "All $TARGET photos taken" else "Photo ${idx + 1} of $TARGET", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                Text(SHORT[idx], color = C.DarkMuted, fontSize = 14.sp)
            }
            GlyphBtn(if (showGuide) "👁" else "🚫") { showGuide = !showGuide }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (i in 0 until TARGET) Box(Modifier.weight(1f).height(4.dp).background(
                when { i < step -> C.Cyan; i == step -> Color.White; else -> Color(0xFF263341) }, RoundedCornerShape(2.dp)))
        }
        Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
            AndroidView(
                factory = { PreviewView(it).apply {
                    implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                    scaleType = PreviewView.ScaleType.FILL_CENTER
                    keepScreenOn = true // do not let the screen sleep mid-capture
                    this.controller = controller; pv = this
                } },
                modifier = Modifier.fillMaxSize()
            )
            GuideOverlay(g, Modifier.fillMaxSize())
            if (showGuide && step < TARGET) HologramGuide(step, g, Modifier.fillMaxSize())
            if (flashAlpha > 0f) Box(Modifier.fillMaxSize().background(Color.White.copy(alpha = flashAlpha)))
            Row(Modifier.align(Alignment.BottomCenter).padding(12.dp).background(Color(0xCC000000), RoundedCornerShape(50)).padding(horizontal = 18.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.size(10.dp).background(if (g.ok) C.Mint else C.Warn, CircleShape))
                Text(g.hint, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        Column(Modifier.fillMaxWidth().background(C.Panel, RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Chip("One face", c.face && c.single); Chip("Centered", c.centered); Chip("Distance", c.dist)
                Chip("Head pose", c.pose); Chip("Eyes open", c.eyes)
                if (STEPS[idx].needsSmile) Chip("Smile", c.smile)
            }
            vm.samples.lastOrNull()?.takeIf { it.state == "rejected" }?.let {
                Text("Last photo was rejected${if (it.note.isNotEmpty()) ": ${it.note}" else ""}. Retaking it.", color = C.Warn, fontSize = 14.sp)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (i in 0 until TARGET) Slot(i + 1, good.getOrNull(i), i == step) { good.getOrNull(i)?.let { s -> vm.send(vm.samples.indexOf(s)) } }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlineBtn("⇄ Flip", Modifier.weight(0.8f), Color(0xFFCBD5DF)) { front = !front }
                val label: String; val enabled: Boolean; val action: () -> Unit
                if (vm.offline) {
                    enabled = vm.copyCount > 0
                    label = if (enabled) "Done · ${vm.copyCount} saved" else "Take photos first"
                    action = vm::finishOffline
                } else {
                    enabled = vm.accepted >= MIN_SAMPLES && !vm.busy
                    label = if (vm.accepted >= MIN_SAMPLES) "Finalize · ${vm.accepted} photos" else "Finalize · ${MIN_SAMPLES - vm.accepted} more needed"
                    action = vm::finalizeEnrollment
                }
                Button(action, Modifier.weight(1.4f).height(56.dp), enabled = enabled, shape = RoundedCornerShape(18.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = C.Teal, contentColor = Color.White,
                        disabledContainerColor = Color(0xFF1C2631), disabledContentColor = C.DarkMuted)) {
                    Text(label, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

// ---------- result (server) ----------

@Composable
fun StatusRow(ok: Boolean, label: String, value: String) = Row(Modifier.fillMaxWidth().padding(vertical = 14.dp, horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
    Box(Modifier.size(28.dp).background(if (ok) C.Green else Color(0xFFC9D1DA), CircleShape), contentAlignment = Alignment.Center) {
        Text(if (ok) "✓" else "…", color = Color.White, fontWeight = FontWeight.Bold)
    }
    Text(label, Modifier.weight(1f).padding(start = 14.dp), color = C.Ink, fontSize = 17.sp)
    Text(value, color = if (ok) C.Green else C.Muted, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
}

@Composable
fun ResultScreen(vm: VM) {
    val ctx = LocalContext.current
    val r = vm.result
    val state = r?.optString("state") ?: "processing"
    val ready = r?.optBoolean("recognition_ready") ?: false
    val failed = state == "failed"
    val (bg, fg, title) = when {
        ready -> Triple(C.GreenBg, C.Green, "Ready for recognition")
        failed -> Triple(Color(0xFFFCE8E6), C.Red, "Enrollment failed")
        else -> Triple(C.AmberBg, C.Amber, "Processing…")
    }
    BackHandler { }
    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Title("Enrollment status")
        if (vm.displayName.isNotEmpty()) Body(vm.displayName)
        Row(Modifier.fillMaxWidth().background(bg, RoundedCornerShape(20.dp)).padding(18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Box(Modifier.size(64.dp).background(fg, CircleShape), contentAlignment = Alignment.Center) {
                if (ready || failed) Text(if (ready) "✓" else "!", color = Color.White, fontSize = 32.sp, fontWeight = FontWeight.Bold)
                else CircularProgressIndicator(Modifier.size(32.dp), color = Color.White, strokeWidth = 3.dp)
            }
            Column { Text(title, color = fg, fontSize = 22.sp, fontWeight = FontWeight.Bold); Text("${vm.accepted} of $TARGET photos accepted", color = fg) }
        }
        CardBox {
            StatusRow(true, "Upload received", "Yes")
            StatusRow(vm.accepted >= MIN_SAMPLES, "Samples accepted", "${vm.accepted} of $TARGET")
            StatusRow(state == "active", "Enrollment active", if (state == "active") "Yes" else state.replaceFirstChar { it.uppercase() })
            StatusRow(ready, "Recognition ready", if (ready) "Yes" else "Not yet")
        }
        r?.optString("message")?.takeIf { it.isNotEmpty() }?.let { Body(it) }
        if (!ready && !failed) Body("While the server is still processing, this screen updates by itself. Tap Refresh to check again.")
        Spacer(Modifier.weight(1f))
        if (vm.copyCount > 0) TextButton({ vm.exportZip { shareZip(ctx, it) } }, Modifier.fillMaxWidth(), enabled = !vm.busy) {
            Text("⇪ Share test photos (ZIP)", color = C.Teal, fontWeight = FontWeight.SemiBold)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlineBtn("Refresh", Modifier.weight(1f)) { vm.refresh() }
            Button(vm::done, Modifier.weight(1.4f).height(56.dp), shape = RoundedCornerShape(18.dp),
                colors = ButtonDefaults.buttonColors(containerColor = C.Teal, contentColor = Color.White)) { Text("Done", fontSize = 17.sp, fontWeight = FontWeight.SemiBold) }
        }
    }
}

// ---------- saved photos (offline) ----------

@Composable
fun Thumb(file: File, label: String, modifier: Modifier) {
    val bmp by produceState<ImageBitmap?>(null, file) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val raw = BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = 8 }) ?: return@runCatching null
                val deg = when (ExifInterface(file.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f; ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f; else -> 0f
                }
                (if (deg == 0f) raw else Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(deg) }, true)).asImageBitmap()
            }.getOrNull()
        }
    }
    Box(modifier.clip(RoundedCornerShape(16.dp)).background(Color(0xFFE1E6EC))) {
        bmp?.let { Image(it, label, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        Text(label, Modifier.align(Alignment.BottomStart).padding(8.dp).background(Color.White, RoundedCornerShape(50)).padding(horizontal = 10.dp, vertical = 4.dp),
            color = C.Ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun SavedScreen(vm: VM) {
    val ctx = LocalContext.current
    var confirmDelete by remember { mutableStateOf(false) }
    BackHandler { vm.leaveSaved() }
    if (confirmDelete) Confirm("Delete saved photos?", "All ${vm.copyCount} photos on this phone will be permanently deleted.",
        "Delete", danger = true, onOk = { confirmDelete = false; vm.deleteSaved() }, onDismiss = { confirmDelete = false })
    val files = vm.copyFiles()
    Page {
        Title("Photos saved")
        Body("Offline capture · nothing was uploaded")
        Row(Modifier.fillMaxWidth().background(C.AmberBg, RoundedCornerShape(16.dp)).padding(14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("ⓘ", color = C.Amber, fontSize = 22.sp)
            Text("These ${files.size} photos exist only on this phone. Share them or delete them below.", color = C.Amber, fontSize = 15.sp)
        }
        files.chunked(3).forEachIndexed { row, chunk ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                chunk.forEachIndexed { i, f ->
                    val n = row * 3 + i
                    Thumb(f, "${n + 1} ${LABELS.getOrElse(n) { "Photo" }}", Modifier.weight(1f).aspectRatio(0.8f))
                }
                repeat(3 - chunk.size) { Spacer(Modifier.weight(1f)) }
            }
        }
        PrimaryBtn("Share ZIP · ${files.size} photos", enabled = !vm.busy && files.isNotEmpty()) { vm.exportZip { shareZip(ctx, it) } }
        OutlineBtn("Delete copies", color = C.Red) { confirmDelete = true }
        TextButton(vm::leaveSaved, Modifier.fillMaxWidth()) { Text("Back", color = C.Teal, fontWeight = FontWeight.SemiBold) }
        Body("Share through WhatsApp, Drive, email or any app. Only with the participant's consent.", Modifier.fillMaxWidth(), TextAlign.Center)
    }
}
