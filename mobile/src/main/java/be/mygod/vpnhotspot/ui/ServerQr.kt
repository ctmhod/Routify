package be.mygod.vpnhotspot.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color as AColor
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface as ASurface
import android.view.TextureView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import be.mygod.vpnhotspot.R
import be.mygod.vpnhotspot.xray.XrayServer
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.MultiFormatWriter
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A server as a QR code, with the two ways to hand it to someone else: the system share sheet with the link, or
 * the clipboard. Drawn with ZXing, the same encoder the Wi-Fi configuration screen already uses.
 */
@Composable
fun ShareServerScreen(server: XrayServer, onBack: () -> Unit) {
    val context = LocalContext.current
    val link = server.toLink()
    val bitmap = remember(link) { serverQrBitmap(link, 900) }
    Dialog(
        onDismissRequest = onBack,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = "Back")
                    }
                    Text(
                        text = server.name.ifBlank { server.host },
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                // The code and the two lines sit in the middle of the screen; the buttons stay at the bottom.
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    Column(
                        Modifier.align(Alignment.Center).verticalScroll(rememberScrollState())
                            .padding(horizontal = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Surface(
                            shape = RoundedCornerShape(24.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ) {
                            if (bitmap != null) Image(
                                bitmap = bitmap.asImageBitmap(),
                                contentDescription = "QR code for this server",
                                modifier = Modifier.padding(16.dp).size(260.dp).clip(RoundedCornerShape(12.dp)),
                            ) else Text("Could not draw the code for this server.", Modifier.padding(24.dp))
                        }
                        Spacer(Modifier.height(16.dp))
                        Text(
                            "Scan this with the other phone's camera, or send the link.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "Anyone with this code can use your server.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
                Column(
                    Modifier.padding(horizontal = 24.dp).padding(bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Button(
                        onClick = {
                            try {
                                val send = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_TEXT, link)
                                }
                                context.startActivity(Intent.createChooser(send, "Share server"))
                            } catch (_: Exception) { }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Share server") }
                    OutlinedButton(
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("Routify server", link))
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Copy link") }
                }
            }
        }
    }
}

private fun serverQrBitmap(text: String, size: Int): Bitmap? = try {
    val hints = mutableMapOf<EncodeHintType, Any>()
    if (!StandardCharsets.ISO_8859_1.newEncoder().canEncode(text)) {
        hints[EncodeHintType.CHARACTER_SET] = StandardCharsets.UTF_8.name()
    }
    val bits = MultiFormatWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
    Bitmap.createBitmap(bits.width, bits.height, Bitmap.Config.RGB_565).also { bmp ->
        for (x in 0 until bits.width) for (y in 0 until bits.height) {
            bmp.setPixel(x, y, if (bits[x, y]) AColor.BLACK else AColor.WHITE)
        }
    }
} catch (_: Throwable) {
    null
}

/**
 * Camera preview that reads a server's QR code with the system camera API and ZXing. Nothing is added until the
 * caller accepts the text it hands back.
 */
@Composable
fun ScanServerScreen(onBack: () -> Unit, onCode: (String) -> Unit) {
    val context = LocalContext.current
    val found = remember { AtomicBoolean(false) }
    var message by remember { mutableStateOf("Point the camera at the QR code") }
    val holder = remember {
        QrCameraHolder(context, found) { text -> Handler(Looper.getMainLooper()).post { onCode(text) } }
    }
    DisposableEffect(Unit) { onDispose { holder.close() } }
    Dialog(
        onDismissRequest = onBack,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(Modifier.fillMaxSize().background(AColor.BLACK.let { androidx.compose.ui.graphics.Color(it) })) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    val view = TextureView(ctx)
                    view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(st: android.graphics.SurfaceTexture, w: Int, h: Int) {
                            holder.start(view, w, h) { why ->
                                Handler(Looper.getMainLooper()).post { message = why }
                            }
                        }
                        override fun onSurfaceTextureSizeChanged(st: android.graphics.SurfaceTexture, w: Int, h: Int) { }
                        override fun onSurfaceTextureDestroyed(st: android.graphics.SurfaceTexture) = true
                        override fun onSurfaceTextureUpdated(st: android.graphics.SurfaceTexture) { }
                    }
                    view
                },
            )
            IconButton(
                onClick = onBack,
                modifier = Modifier.padding(top = 32.dp, start = 12.dp).align(Alignment.TopStart),
            ) {
                Icon(
                    painterResource(R.drawable.ic_arrow_back),
                    contentDescription = "Back",
                    tint = androidx.compose.ui.graphics.Color.White,
                )
            }
            Surface(
                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
                shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                color = MaterialTheme.colorScheme.surface,
            ) {
                Column(
                    Modifier.padding(horizontal = 24.dp, vertical = 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("Scan a server code", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Nothing is added until the code is read.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** Minimal Camera2 plumbing: open the back camera, preview on a TextureView, analyse frames for a QR code. */
private class QrCameraHolder(
    private val context: Context,
    private val found: AtomicBoolean,
    private val onCode: (String) -> Unit,
) {
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private val zxing = MultiFormatReader().apply {
        setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)))
    }

    fun start(view: TextureView, width: Int, height: Int, onError: (String) -> Unit) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED) {
            onError("Camera permission is needed to scan a code.")
            return
        }
        try {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = manager.cameraIdList.firstOrNull { c ->
                manager.getCameraCharacteristics(c).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            } ?: manager.cameraIdList.firstOrNull() ?: run {
                onError("No camera on this device.")
                return
            }
            val t = HandlerThread("routify-camera").also { it.start() }
            thread = t
            val looper = t.looper ?: run {
                onError("The camera could not start on this device.")
                return
            }
            handler = Handler(looper)
            val surfaceTexture = view.surfaceTexture ?: run {
                onError("The camera preview is not ready.")
                return
            }
            val chars = manager.getCameraCharacteristics(id)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()
            val pick = sizes.filter { it.width <= 1280 && it.height <= 960 }.maxByOrNull { it.width * it.height }
                ?: android.util.Size(640, 480)
            surfaceTexture.setDefaultBufferSize(pick.width, pick.height)
            val preview = ASurface(surfaceTexture)
            val r = ImageReader.newInstance(pick.width, pick.height, ImageFormat.YUV_420_888, 2)
            val sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val degrees = when (context.display?.rotation ?: ASurface.ROTATION_0) {
                ASurface.ROTATION_90 -> 90
                ASurface.ROTATION_180 -> 180
                ASurface.ROTATION_270 -> 270
                else -> 0
            }
            val turn = (sensor - degrees + 360) % 360
            view.post {
                val vw = view.width.toFloat()
                val vh = view.height.toFloat()
                if (vw <= 0f || vh <= 0f) return@post
                val m = Matrix()
                m.postRotate(turn.toFloat(), vw / 2f, vh / 2f)
                val rotated = turn % 180 != 0
                val bw = if (rotated) pick.height.toFloat() else pick.width.toFloat()
                val bh = if (rotated) pick.width.toFloat() else pick.height.toFloat()
                val scale = maxOf(vw / bw, vh / bh)
                m.postScale(scale, scale, vw / 2f, vh / 2f)
                view.setTransform(m)
            }
            reader = r
            r.setOnImageAvailableListener({ ir ->
                val image = ir.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    if (!found.get()) {
                        val plane = image.planes[0]
                        val buffer = plane.buffer
                        val w = image.width
                        val h = image.height
                        val stride = plane.rowStride
                        // Row by row: the plane has padding, and handing ZXing the raw buffer with the wrong width
                        // turns the picture into noise.
                        val data = ByteArray(w * h)
                        val row = ByteArray(stride)
                        for (y in 0 until h) {
                            buffer.position(y * stride)
                            val n = minOf(stride, buffer.remaining())
                            buffer.get(row, 0, n)
                            System.arraycopy(row, 0, data, y * w, minOf(n, w))
                        }
                        val source = PlanarYUVLuminanceSource(data, w, h, 0, 0, w, h, false)
                        try {
                            val text = zxing.decodeWithState(BinaryBitmap(HybridBinarizer(source)))?.text
                            if (!text.isNullOrBlank() && found.compareAndSet(false, true)) onCode(text)
                        } catch (_: Throwable) {
                        } finally {
                            zxing.reset()
                        }
                    }
                } finally {
                    image.close()
                }
            }, handler)
            @Suppress("MissingPermission")
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    device = camera
                    try {
                        val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(preview)
                            addTarget(r.surface)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        }.build()
                        camera.createCaptureSession(
                            listOf(preview, r.surface),
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(s: CameraCaptureSession) {
                                    session = s
                                    try { s.setRepeatingRequest(request, null, handler) } catch (_: Throwable) { }
                                }

                                override fun onConfigureFailed(s: CameraCaptureSession) {
                                    onError("The camera could not start.")
                                }
                            },
                            handler,
                        )
                    } catch (e: Throwable) {
                        onError("The camera could not start (${e.javaClass.simpleName}).")
                    }
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    device = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    device = null
                    onError("The camera reported an error ($error).")
                }
            }, handler)
        } catch (e: Throwable) {
            onError("The camera did not open (${e.javaClass.simpleName}). Paste the link instead.")
        }
    }

    fun close() {
        try { session?.close() } catch (_: Throwable) { }
        try { device?.close() } catch (_: Throwable) { }
        try { reader?.close() } catch (_: Throwable) { }
        try { thread?.quitSafely() } catch (_: Throwable) { }
        session = null
        device = null
        reader = null
        thread = null
        handler = null
    }
}
