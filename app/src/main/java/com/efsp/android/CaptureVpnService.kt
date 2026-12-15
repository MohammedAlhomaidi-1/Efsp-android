package com.efsp.android

import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log

class CaptureVpnService : VpnService() {

    private var tunInterface: ParcelFileDescriptor? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(TAG, "onStartCommand")
        if (tunInterface == null) {
            startCapture()
        }
        return START_STICKY
    }

    private fun startCapture() {
        try {
            val builder = Builder()
                .setSession("efsp-capture")
                .addAddress("10.0.0.2", 32)
                .addRoute("0.0.0.0", 0)
                .addDnsServer("8.8.8.8")
                .setMtu(1500)

            tunInterface = builder.establish()
            if (tunInterface == null) {
                Log.e(TAG, "establish() returned null")
            } else {
                Log.i(TAG, "VPN established, fd=${tunInterface!!.fd}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "startCapture failed", e)
        }
    }

    override fun onDestroy() {
        tunInterface?.close()
        tunInterface = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "efsp-capture"
    }
}
