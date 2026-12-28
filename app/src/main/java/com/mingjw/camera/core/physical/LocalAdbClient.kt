package com.mingjw.camera.core.physical

import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Lightweight pure-Kotlin ADB client that communicates with the local `adbd` on `127.0.0.1:5555`.
 *
 * On userdebug / engineering Android builds, `adbd` runs as root. By enabling TCP debugging once
 * (`persist.adb.tcp.port 5555`), the app can directly execute privileged shell commands (e.g.,
 * updating AUX camera whitelists and restarting cameraserver) over the local loopback socket
 * without requiring `su` binaries or kernel root management.
 */
object LocalAdbClient {

    private const val A_CNXN = 0x4e584e43 // 'CNXN'
    private const val A_OPEN = 0x4e45504f // 'OPEN'
    private const val A_OKAY = 0x59414b4f // 'OKAY'
    private const val A_CLSE = 0x45534c43 // 'CLSE'
    private const val A_WRTE = 0x45545257 // 'WRTE'

    private const val A_VERSION = 0x01000000
    private const val MAX_DATA = 262144

    fun executeShell(
        command: String,
        host: String = "127.0.0.1",
        port: Int = 5555,
        timeoutMs: Int = 5000
    ): Result<String> = runCatching {
        val socket = Socket()
        socket.connect(InetSocketAddress(host, port), timeoutMs)
        socket.soTimeout = timeoutMs

        val out = socket.getOutputStream()
        val inStream = socket.getInputStream()

        try {
            // 1. Send CNXN handshake
            val cnxnPayload = "host::\u0000".toByteArray(Charsets.UTF_8)
            sendMessage(out, A_CNXN, A_VERSION, MAX_DATA, cnxnPayload)

            // Receive CNXN response
            val cnxnMsg = receiveMessage(inStream)
            check(cnxnMsg.cmd == A_CNXN) {
                "ADB 握手失败，非预期的响应代码: 0x${Integer.toHexString(cnxnMsg.cmd)}"
            }

            // 2. Send OPEN command
            val localId = 1
            val cmdPayload = "shell:$command\u0000".toByteArray(Charsets.UTF_8)
            sendMessage(out, A_OPEN, localId, 0, cmdPayload)

            // Receive OPEN response (OKAY)
            val openMsg = receiveMessage(inStream)
            check(openMsg.cmd == A_OKAY) {
                "ADB 打开通道失败: 0x${Integer.toHexString(openMsg.cmd)}"
            }
            val remoteId = openMsg.arg0

            // 3. Receive WRTE packets until CLSE
            val outputBuilder = StringBuilder()
            while (true) {
                val msg = receiveMessage(inStream)
                when (msg.cmd) {
                    A_WRTE -> {
                        if (msg.data.isNotEmpty()) {
                            outputBuilder.append(String(msg.data, Charsets.UTF_8))
                        }
                        sendMessage(out, A_OKAY, localId, remoteId, byteArrayOf())
                    }
                    A_CLSE -> {
                        break
                    }
                }
            }
            outputBuilder.toString().trim()
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun sendMessage(out: OutputStream, cmd: Int, arg0: Int, arg1: Int, data: ByteArray) {
        var checksum = 0
        for (b in data) {
            checksum += (b.toInt() and 0xFF)
        }
        val magic = cmd xor -1

        val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        header.putInt(cmd)
        header.putInt(arg0)
        header.putInt(arg1)
        header.putInt(data.size)
        header.putInt(checksum)
        header.putInt(magic)

        out.write(header.array())
        if (data.isNotEmpty()) {
            out.write(data)
        }
        out.flush()
    }

    private data class AdbMsg(val cmd: Int, val arg0: Int, val arg1: Int, val data: ByteArray)

    private fun receiveMessage(inStream: InputStream): AdbMsg {
        val headerBytes = ByteArray(24)
        readFully(inStream, headerBytes)
        val header = ByteBuffer.wrap(headerBytes).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = header.int
        val arg0 = header.int
        val arg1 = header.int
        val dataLen = header.int
        val dataCheck = header.int
        val magic = header.int

        val data = if (dataLen > 0) {
            val payload = ByteArray(dataLen)
            readFully(inStream, payload)
            payload
        } else {
            byteArrayOf()
        }
        return AdbMsg(cmd, arg0, arg1, data)
    }

    private fun readFully(inStream: InputStream, b: ByteArray) {
        var total = 0
        while (total < b.size) {
            val r = inStream.read(b, total, b.size - total)
            if (r < 0) throw java.io.EOFException("ADB 数据流异常中断")
            total += r
        }
    }
}
