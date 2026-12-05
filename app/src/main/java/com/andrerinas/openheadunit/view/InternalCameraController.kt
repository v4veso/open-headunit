package com.andrerinas.openheadunit.view

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Size
import android.view.Surface
import androidx.annotation.RequiresApi
import com.andrerinas.openheadunit.utils.AppLog
import kotlin.math.abs

/**
 * Shows one of the tablet's own cameras (back or front) in the camera window, through Camera2.
 * Same job as UsbCameraController, for when the driver picks the built-in camera instead.
 */
@RequiresApi(Build.VERSION_CODES.LOLLIPOP)
class InternalCameraController(
    context: Context,
    private val cameraId: String,
    private val onStatus: (String?) -> Unit
) {
    private val manager = context.applicationContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val main = Handler(Looper.getMainLooper())
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null

    @SuppressLint("MissingPermission") // the overlay checks CAMERA before starting
    fun start(texture: SurfaceTexture, surface: Surface) {
        stop()
        val id = cameraId
        val size = previewSize(id)
        texture.setDefaultBufferSize(size.width, size.height)
        val t = HandlerThread("InternalCamera").also { it.start() }
        thread = t
        handler = Handler(t.looper)
        status("Abrindo câmera do tablet…")
        try {
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    camera = device
                    startPreview(device, surface)
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    camera = null
                    status("A câmera do tablet foi desconectada.")
                }

                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    camera = null
                    AppLog.w("InternalCamera: error $error")
                    status("Não foi possível abrir a câmera do tablet (código $error).")
                }
            }, handler)
        } catch (e: Exception) {
            AppLog.w("InternalCamera: open failed: ${e.message}")
            status("Não foi possível abrir a câmera do tablet.")
        }
    }

    fun stop() {
        try { session?.close() } catch (e: Exception) {}
        try { camera?.close() } catch (e: Exception) {}
        session = null
        camera = null
        thread?.quitSafely()
        thread = null
        handler = null
    }

    private fun startPreview(device: CameraDevice, surface: Surface) {
        try {
            @Suppress("DEPRECATION")
            device.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    try {
                        val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(surface)
                            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        }.build()
                        s.setRepeatingRequest(request, null, handler)
                        status(null)
                    } catch (e: Exception) {
                        AppLog.w("InternalCamera: preview failed: ${e.message}")
                        status("Não foi possível mostrar a câmera do tablet.")
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    status("Não foi possível mostrar a câmera do tablet.")
                }
            }, handler)
        } catch (e: Exception) {
            AppLog.w("InternalCamera: session failed: ${e.message}")
            status("Não foi possível mostrar a câmera do tablet.")
        }
    }

    companion object {
        /** Every camera Android exposes, labelled for the selector: Traseira, Frontal, Externa... */
        fun list(context: Context): List<Pair<String, String>> {
            return try {
                val m = context.applicationContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                val counts = HashMap<String, Int>()
                m.cameraIdList.map { id ->
                    val base = when (m.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)) {
                        CameraCharacteristics.LENS_FACING_FRONT -> "Frontal"
                        CameraCharacteristics.LENS_FACING_BACK -> "Traseira"
                        else -> "Externa"
                    }
                    val n = (counts[base] ?: 0) + 1
                    counts[base] = n
                    id to (if (n == 1) base else "$base $n")
                }
            } catch (e: Exception) {
                emptyList()
            }
        }
    }

    /** A 16:9 size near 1280x720: sharp enough for a mirror, light enough for an older tablet. */
    private fun previewSize(id: String): Size {
        return try {
            val map = manager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(SurfaceTexture::class.java)
            sizes?.minByOrNull { abs(it.width * it.height - 1280 * 720) } ?: Size(1280, 720)
        } catch (e: Exception) {
            Size(1280, 720)
        }
    }

    private fun status(text: String?) {
        main.post { onStatus(text) }
    }
}
