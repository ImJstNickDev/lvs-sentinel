package org.lvs.sentinel

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.TextureView
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.max

/** Minimal QR scanner: Camera2 preview + ZXing on the luminance plane. Returns EXTRA_TEXT. */
class ScanActivity : Activity(), TextureView.SurfaceTextureListener {
    private lateinit var texture: TextureView
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var size = Size(1280, 720)
    private var sensorOrientation = 90
    private val decoder = QrDecoder()
    @Volatile private var done = false
    private var opening = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_scan)
        texture = findViewById(R.id.preview)
        findViewById<android.view.View>(R.id.cancel).setOnClickListener { finish() }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED) {
            setResult(RESULT_FIRST_USER)          // permission refused
            finish()
        }
        // On grant, onResume follows and opens the camera.
    }

    override fun onResume() {
        super.onResume()
        thread = HandlerThread("lvs-scan").also { it.start(); handler = Handler(it.looper) }
        if (texture.isAvailable) open() else texture.surfaceTextureListener = this
    }

    override fun onPause() {
        close()
        thread?.quitSafely()
        thread = null
        handler = null
        super.onPause()
    }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) = open()
    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = transform()
    override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = true
    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}

    private fun open() {
        if (opening || handler == null || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        opening = true
        val cm = getSystemService(CameraManager::class.java)
        val id = cm.cameraIdList.firstOrNull {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: cm.cameraIdList.firstOrNull() ?: run { finish(); return }
        val chars = cm.getCameraCharacteristics(id)
        sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        // Closest to 1280x720: sharp enough for a printed QR, light to decode.
        size = map.getOutputSizes(ImageFormat.YUV_420_888).minByOrNull { abs(it.width * it.height - 1280 * 720) } ?: size
        reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2).also {
            it.setOnImageAvailableListener({ r -> analyze(r) }, handler)
        }
        texture.surfaceTexture?.setDefaultBufferSize(size.width, size.height)
        transform()
        try {
            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    camera = device
                    startSession(device)
                }
                override fun onDisconnected(device: CameraDevice) { device.close(); camera = null }
                override fun onError(device: CameraDevice, error: Int) {
                    Log.w(TAG, "camera error $error"); device.close(); camera = null
                }
            }, handler)
        } catch (e: Exception) {
            Log.w(TAG, "camera open failed", e)
            finish()
        }
    }

    private fun startSession(device: CameraDevice) {
        val preview = Surface(texture.surfaceTexture ?: return)
        val target = reader?.surface ?: return
        val executor = Executor { r -> handler?.post(r) }
        val outputs = listOf(OutputConfiguration(preview), OutputConfiguration(target))
        try {
            device.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(preview)
                        addTarget(target)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    }
                    try { s.setRepeatingRequest(req.build(), null, handler) } catch (e: Exception) { Log.w(TAG, "preview", e) }
                }
                override fun onConfigureFailed(s: CameraCaptureSession) { finish() }
            }))
        } catch (e: Exception) {
            Log.w(TAG, "camera session failed", e)
            runOnUiThread { finish() }
        }
    }

    private fun analyze(r: ImageReader) {
        val image = r.acquireLatestImage() ?: return
        try {
            if (done) return
            val plane = image.planes[0]
            val buf = plane.buffer
            val data = ByteArray(buf.remaining())
            buf.get(data)
            val text = decoder.decode(data, plane.rowStride, image.width, image.height)
            if (text != null) {
                done = true
                runOnUiThread {
                    setResult(RESULT_OK, Intent().putExtra(EXTRA_TEXT, text))
                    finish()
                }
            }
        } finally {
            image.close()
        }
    }

    /** Centre-crop the preview, upright for the current display rotation. */
    private fun transform() {
        val vw = texture.width.toFloat()
        val vh = texture.height.toFloat()
        if (vw == 0f || vh == 0f) return
        val displayDeg = when (display?.rotation ?: Surface.ROTATION_0) {
            Surface.ROTATION_90 -> 90; Surface.ROTATION_180 -> 180; Surface.ROTATION_270 -> 270; else -> 0
        }
        // The camera stream reaches the TextureView already upright for the natural orientation.
        val (cw, ch) = if (sensorOrientation % 180 == 90) size.height.toFloat() to size.width.toFloat()
                       else size.width.toFloat() to size.height.toFloat()
        val (dw, dh) = if (displayDeg % 180 == 90) ch to cw else cw to ch
        val cx = vw / 2
        val cy = vh / 2
        val m = Matrix()
        m.setScale(cw / vw, ch / vh, cx, cy)
        m.postRotate(-displayDeg.toFloat(), cx, cy)
        val s = max(vw / dw, vh / dh)
        m.postScale(s, s, cx, cy)
        texture.setTransform(m)
    }

    private fun close() {
        try { session?.close() } catch (_: Exception) {}
        session = null
        camera?.close()
        camera = null
        reader?.close()
        reader = null
        opening = false
    }

    companion object {
        const val EXTRA_TEXT = "text"
    }
}
