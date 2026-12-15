package com.efsp.android

import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

class CaptureVpnService : VpnService() {

    private var tunInterface: ParcelFileDescriptor? = null
    @Volatile private var running = false
    private var captureThread: Thread? = null

    private val udpChannels = ConcurrentHashMap<String, DatagramChannel>()
    private val tcpChannels = ConcurrentHashMap<String, SocketChannel>()

    companion object {
        private const val TAG = "efsp-capture"
        private const val GAME_PACKAGE = "jp.konami.pesam"
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(TAG, "onStartCommand")
        if (!running) {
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
                .addDisallowedApplication(packageName)
                .addAllowedApplication(GAME_PACKAGE)

            tunInterface = builder.establish()
            if (tunInterface == null) {
                Log.e(TAG, "establish() returned null")
                return
            }
            Log.i(TAG, "VPN established for $GAME_PACKAGE, fd=${tunInterface!!.fd}")
            running = true
            captureThread = thread(name = "efsp-capture-loop") {
                captureLoop()
            }
        } catch (e: Exception) {
            Log.e(TAG, "startCapture failed", e)
        }
    }

    private fun captureLoop() {
        val input = FileInputStream(tunInterface!!.fileDescriptor)
        val buffer = ByteArray(32767)

        while (running) {
            try {
                val length = input.read(buffer)
                if (length <= 0) continue

                val version = (buffer[0].toInt() and 0xF0) shr 4
                if (version != 4) continue

                val ihl = (buffer[0].toInt() and 0x0F) * 4
                val protocol = buffer[9].toInt() and 0xFF
                val srcIp = ipToString(buffer, 12)
                val dstIp = ipToString(buffer, 16)

                if (srcIp != "10.0.0.2") continue

                when (protocol) {
                    17 -> handleUdp(buffer, length, ihl, srcIp, dstIp)
                    6 -> handleTcp(buffer, length, ihl, srcIp, dstIp)
                }
            } catch (e: Exception) {
                if (running) Log.e(TAG, "captureLoop error", e)
            }
        }
    }

    private fun handleUdp(buffer: ByteArray, length: Int, ihl: Int, srcIp: String, dstIp: String) {
        if (length < ihl + 8) return
        val srcPort = ((buffer[ihl].toInt() and 0xFF) shl 8) or (buffer[ihl + 1].toInt() and 0xFF)
        val dstPort = ((buffer[ihl + 2].toInt() and 0xFF) shl 8) or (buffer[ihl + 3].toInt() and 0xFF)
        val udpLength = ((buffer[ihl + 4].toInt() and 0xFF) shl 8) or (buffer[ihl + 5].toInt() and 0xFF)
        val payloadOffset = ihl + 8
        val payloadLength = udpLength - 8
        if (payloadLength <= 0) return

        Log.d(TAG, "GAME UDP $srcPort -> $dstIp:$dstPort ($payloadLength bytes)")

        val key = "$srcPort-$dstIp:$dstPort"
        val channel = udpChannels.getOrPut(key) {
            DatagramChannel.open().also { ch ->
                protect(ch.socket())
                ch.configureBlocking(false)
            }
        }
        try {
            val payload = ByteBuffer.wrap(buffer, payloadOffset, payloadLength)
            channel.send(payload, InetSocketAddress(InetAddress.getByName(dstIp), dstPort))
        } catch (e: Exception) {
            Log.e(TAG, "UDP forward failed", e)
        }
    }

    private fun handleTcp(buffer: ByteArray, length: Int, ihl: Int, srcIp: String, dstIp: String) {
        if (length < ihl + 20) return
        val srcPort = ((buffer[ihl].toInt() and 0xFF) shl 8) or (buffer[ihl + 1].toInt() and 0xFF)
        val dstPort = ((buffer[ihl + 2].toInt() and 0xFF) shl 8) or (buffer[ihl + 3].toInt() and 0xFF)
        val dataOffset = ((buffer[ihl + 12].toInt() and 0xF0) shr 4) * 4
        val payloadOffset = ihl + dataOffset
        val payloadLength = length - payloadOffset
        if (payloadLength <= 0) return

        Log.d(TAG, "GAME TCP $srcPort -> $dstIp:$dstPort ($payloadLength bytes)")

        val key = "$dstIp:$dstPort"
        val channel = tcpChannels.getOrPut(key) {
            SocketChannel.open().also { ch ->
                protect(ch.socket())
                ch.configureBlocking(false)
                try {
                    ch.connect(InetSocketAddress(InetAddress.getByName(dstIp), dstPort))
                } catch (_: Exception) {}
            }
        }
        try {
            if (channel.isConnected) {
                channel.write(ByteBuffer.wrap(buffer, payloadOffset, payloadLength))
            }
        } catch (e: Exception) {
            Log.e(TAG, "TCP forward failed", e)
        }
    }

    private fun ipToString(buf: ByteArray, offset: Int): String {
        return "${buf[offset].toInt() and 0xFF}.${buf[offset + 1].toInt() and 0xFF}." +
               "${buf[offset + 2].toInt() and 0xFF}.${buf[offset + 3].toInt() and 0xFF}"
    }

    override fun onDestroy() {
        Log.d(TAG, "onDestroy")
        running = false
        captureThread?.interrupt()
        udpChannels.values.forEach { runCatching { it.close() } }
        udpChannels.clear()
        tcpChannels.values.forEach { runCatching { it.close() } }
        tcpChannels.clear()
        tunInterface?.close()
        tunInterface = null
        super.onDestroy()
    }
}
