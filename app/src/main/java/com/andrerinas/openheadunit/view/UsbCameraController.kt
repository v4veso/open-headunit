package com.andrerinas.openheadunit.view

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.os.Handler
import android.os.Looper
import android.view.Surface
import com.andrerinas.openheadunit.utils.AppLog
import com.herohan.uvcapp.CameraException
import com.herohan.uvcapp.CameraHelper
import com.herohan.uvcapp.ICameraHelper
import com.serenegiant.utils.UVCUtils

/**
 * Shows a USB (UVC) camera plugged in through an OTG adapter, such as a reversing camera or a
 * webcam used as a digital rear-view mirror. It draws into the Surface it is given, so the
 * overlay owns the view and this class owns only the camera.
 *
 * Needs Android 5.0 or newer (the UVC library's minimum); the caller checks that first.
 * Status messages are in Portuguese because they go straight onto the panel.
 */
class UsbCameraController(context: Context, private val onStatus: (String?) -> Unit) {
    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var helper: ICameraHelper? = null
    private var surface: Surface? = null
    private var device: UsbDevice? = null

    private val callback = object : ICameraHelper.StateCallback {
        override fun onAttach(device: UsbDevice) {
            AppLog.i("UsbCamera: attached ${device.deviceName} class=${device.deviceClass}")
            if (this@UsbCameraController.device == null && isCamera(device)) select(device)
        }

        override fun onDeviceOpen(device: UsbDevice, isFirstOpen: Boolean) {
            AppLog.i("UsbCamera: device open, opening camera")
            helper?.openCamera()
        }

        override fun onCameraOpen(device: UsbDevice) {
            val h = helper ?: return
            h.startPreview()
            surface?.let { h.addSurface(it, false) }
            val size = h.previewSize
            AppLog.i("UsbCamera: preview ${size?.width}x${size?.height}")
            status(null)
        }

        override fun onCameraClose(device: UsbDevice) {
            surface?.let { helper?.removeSurface(it) }
            status("Câmera fechada")
        }

        override fun onDeviceClose(device: UsbDevice) {}

        override fun onDetach(device: UsbDevice) {
            if (device == this@UsbCameraController.device) {
                this@UsbCameraController.device = null
                status("Câmera desconectada. Conecte a câmera USB pelo adaptador OTG.")
            }
        }

        override fun onCancel(device: UsbDevice) {
            if (device == this@UsbCameraController.device) this@UsbCameraController.device = null
            status("Permissão USB negada. Toque no botão da câmera para tentar de novo.")
        }

        override fun onError(device: UsbDevice, e: CameraException) {
            AppLog.w("UsbCamera: error code=${e.code}")
            if (device == this@UsbCameraController.device) this@UsbCameraController.device = null
            status("Erro ao abrir a câmera. Desconecte e conecte de novo.")
        }
    }

    val isRunning: Boolean get() = helper != null

    fun start(target: Surface) {
        surface = target
        if (helper != null) return
        try {
            UVCUtils.init(appContext)
            val h = CameraHelper()
            helper = h
            h.setStateCallback(callback)
            status("Procurando câmera USB…")
            // A camera plugged in before the panel opened does not always raise onAttach.
            main.postDelayed({ pickExisting() }, 800L)
        } catch (t: Throwable) {
            AppLog.w("UsbCamera: could not start: ${t.message}")
            helper = null
            status("Não foi possível iniciar o leitor de câmera neste aparelho.")
        }
    }

    fun stop() {
        main.removeCallbacksAndMessages(null)
        val h = helper ?: return
        helper = null
        device = null
        try {
            surface?.let { h.removeSurface(it) }
            h.setStateCallback(null)
            h.release()
        } catch (t: Throwable) {
            AppLog.w("UsbCamera: release failed: ${t.message}")
        }
    }

    private fun pickExisting() {
        if (device != null) return
        val list = try { helper?.deviceList } catch (t: Throwable) { null }
        val cam = list?.firstOrNull { isCamera(it) } ?: list?.firstOrNull()
        if (cam != null) {
            select(cam)
        } else {
            status("Nenhuma câmera encontrada. Conecte a câmera USB pelo adaptador OTG.")
        }
    }

    private fun select(cam: UsbDevice) {
        device = cam
        status("Abrindo câmera… se o Android pedir, permita o acesso.")
        helper?.selectDevice(cam)
    }

    private fun status(text: String?) {
        main.post { onStatus(text) }
    }

    private fun isCamera(d: UsbDevice): Boolean {
        if (d.deviceClass == UsbConstants.USB_CLASS_VIDEO) return true
        for (i in 0 until d.interfaceCount) {
            if (d.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_VIDEO) return true
        }
        return false
    }
}
