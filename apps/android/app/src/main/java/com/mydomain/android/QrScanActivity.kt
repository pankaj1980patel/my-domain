package com.mydomain.android

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.util.TypedValue
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.mydomain.android.core.JoinLinks

/**
 * "Scan QR code" on the sign-in screen: the back camera, and ZXing reading
 * each frame's brightness (QR codes need no colour) until it finds a join
 * link. Returns it as [EXTRA_TEXT]; anything else gets a short "not a
 * my-domain code" and scanning goes on. Portrait only, so the preview's
 * rotation is Android's own (TextureView turns the camera's picture
 * upright for the natural orientation) and only its scale is set here.
 */
class QrScanActivity : Activity() {
    companion object {
        const val EXTRA_TEXT = "text"
        private const val TAG = "mydomain_qr"
        private const val ASK_CAMERA = 51
        /** Frames decoded are at most this big: plenty for a QR code on a
         *  screen, and quick to read. */
        private const val DECODE_MAX = 1280 * 720
        private const val PREVIEW_MAX = 1920 * 1080
    }

    private lateinit var texture: TextureView
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var previewSize: Size? = null
    private val qr = QRCodeReader()
    private val hints = mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE))
    @Volatile private var found = false
    private var lastWrong = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val dp = { v: Int -> TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt() }
        texture = TextureView(this)
        val frame = android.view.View(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setStroke(dp(3), Color.WHITE)
            }
        }
        val hint = TextView(this).apply {
            text = getString(R.string.qr_scan_hint)
            setTextColor(Color.WHITE)
            textSize = 16f
            gravity = Gravity.CENTER
            setShadowLayer(dp(4).toFloat(), 0f, 0f, Color.BLACK)
        }
        val close = ImageButton(this).apply {
            setImageResource(R.drawable.ic_lucide_x)
            setColorFilter(Color.WHITE)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x66000000) }
            contentDescription = getString(R.string.qr_close)
            setOnClickListener { finish() }
        }
        setContentView(
            FrameLayout(this).apply {
                setBackgroundColor(Color.BLACK)
                addView(texture, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                addView(frame, FrameLayout.LayoutParams(dp(250), dp(250), Gravity.CENTER))
                addView(
                    hint,
                    FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM).apply {
                        setMargins(dp(24), 0, dp(24), dp(72))
                    },
                )
                addView(
                    close,
                    FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.START).apply {
                        setMargins(dp(16), dp(40), 0, 0)
                    },
                )
            },
        )
    }

    override fun onResume() {
        super.onResume()
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startWhenReady()
        } else {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), ASK_CAMERA)
        }
    }

    override fun onPause() {
        stop()
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != ASK_CAMERA) return
        // onResume runs again after the prompt and starts the camera.
        if (grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, R.string.qr_camera_denied, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private fun startWhenReady() {
        if (device != null) return
        if (texture.isAvailable) {
            open()
            return
        }
        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) = open()
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = fit()
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
    }

    private fun open() {
        if (device != null || isFinishing) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        val cm = getSystemService(CameraManager::class.java) ?: return fail()
        val id = runCatching {
            cm.cameraIdList.firstOrNull {
                cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: cm.cameraIdList.firstOrNull()
        }.getOrNull() ?: return fail()
        val map = runCatching {
            cm.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        }.getOrNull() ?: return fail()
        val pick = { sizes: Array<Size>?, max: Int ->
            sizes.orEmpty().filter { it.width * it.height <= max }.maxByOrNull { it.width * it.height }
        }
        val preview = pick(map.getOutputSizes(SurfaceTexture::class.java), PREVIEW_MAX) ?: return fail()
        val decode = pick(map.getOutputSizes(ImageFormat.YUV_420_888), DECODE_MAX) ?: return fail()
        previewSize = preview
        val t = HandlerThread("qr-scan").also { it.start() }
        thread = t
        val h = Handler(t.looper)
        handler = h
        reader = ImageReader.newInstance(decode.width, decode.height, ImageFormat.YUV_420_888, 2).also { r ->
            r.setOnImageAvailableListener({ read(it) }, h)
        }
        fit()
        try {
            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    device = d
                    startSession(d)
                }
                override fun onDisconnected(d: CameraDevice) {
                    d.close()
                    if (device === d) device = null
                }
                override fun onError(d: CameraDevice, error: Int) {
                    d.close()
                    if (device === d) device = null
                    runOnUiThread { fail() }
                }
            }, h)
        } catch (e: Exception) {
            Log.w(TAG, "can't open the camera: $e")
            fail()
        }
    }

    private fun startSession(d: CameraDevice) {
        val st = texture.surfaceTexture ?: return
        val size = previewSize ?: return
        val r = reader ?: return
        st.setDefaultBufferSize(size.width, size.height)
        val surface = Surface(st)
        runCatching {
            @Suppress("DEPRECATION")
            d.createCaptureSession(listOf(surface, r.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (device !== d) return s.close()
                    session = s
                    val req = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(surface)
                        addTarget(r.surface)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    }
                    runCatching { s.setRepeatingRequest(req.build(), null, handler) }
                }
                override fun onConfigureFailed(s: CameraCaptureSession) = runOnUiThread { fail() }
            }, handler)
        }.onFailure { Log.w(TAG, "no session: $it"); runOnUiThread { fail() } }
    }

    /** Fill the screen with the preview, cropped, never stretched. The
     *  camera's picture is landscape; upright on a portrait screen it's
     *  [Size.height] wide. */
    private fun fit() = runOnUiThread {
        val size = previewSize ?: return@runOnUiThread
        val vw = texture.width.toFloat()
        val vh = texture.height.toFloat()
        if (vw == 0f || vh == 0f) return@runOnUiThread
        val cw = size.height.toFloat()
        val ch = size.width.toFloat()
        val s = maxOf(vw / cw, vh / ch)
        texture.setTransform(Matrix().apply { setScale(cw * s / vw, ch * s / vh, vw / 2, vh / 2) })
    }

    /** One frame: its brightness plane to ZXing. Camera thread. */
    private fun read(r: ImageReader) {
        val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return
        try {
            if (found) return
            val plane = img.planes[0]
            val w = img.width
            val h = img.height
            val stride = plane.rowStride
            val buf = plane.buffer
            val data = ByteArray(w * h)
            if (stride == w) {
                buf.get(data, 0, minOf(data.size, buf.remaining()))
            } else {
                for (row in 0 until h) {
                    buf.position(row * stride)
                    buf.get(data, row * w, minOf(w, buf.remaining()))
                }
            }
            val bitmap = BinaryBitmap(HybridBinarizer(PlanarYUVLuminanceSource(data, w, h, 0, 0, w, h, false)))
            val text = runCatching { qr.decode(bitmap, hints).text }.getOrNull()
            qr.reset()
            if (text != null) runOnUiThread { onText(text) }
        } catch (e: Exception) {
            Log.w(TAG, "frame: $e")
        } finally {
            img.close()
        }
    }

    private fun onText(text: String) {
        if (found) return
        if (JoinLinks.isJoinLink(text)) {
            found = true
            setResult(RESULT_OK, Intent().putExtra(EXTRA_TEXT, text))
            finish()
            return
        }
        // Some other QR code: say so now and then, and keep looking.
        val now = SystemClock.elapsedRealtime()
        if (now - lastWrong > 3_000) {
            lastWrong = now
            Toast.makeText(this, R.string.qr_not_join, Toast.LENGTH_SHORT).show()
        }
    }

    private fun fail() {
        if (isFinishing) return
        Toast.makeText(this, R.string.qr_no_camera, Toast.LENGTH_LONG).show()
        finish()
    }

    private fun stop() {
        runCatching { session?.close() }
        session = null
        runCatching { device?.close() }
        device = null
        runCatching { reader?.close() }
        reader = null
        thread?.quitSafely()
        thread = null
        handler = null
    }
}
