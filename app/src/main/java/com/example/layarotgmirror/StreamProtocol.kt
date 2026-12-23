package com.example.layarotgmirror

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer

object StreamProtocol {
    const val MAGIC = 0x4C4F5447 // "LOTG"
    const val VERSION: Byte = 1

    const val TYPE_CONFIG: Byte = 1
    const val TYPE_VIDEO: Byte = 2
    const val TYPE_PING: Byte = 3

    const val FLAG_NONE: Byte = 0
    const val FLAG_KEYFRAME: Byte = 1

    const val DEFAULT_PORT = 5000
    private const val MAX_PAYLOAD_BYTES = 16 * 1024 * 1024 // 16 MB safety guard

    data class Packet(
        val type: Byte,
        val flags: Byte,
        val timestampUs: Long,
        val payload: ByteArray
    )

    data class ConfigData(
        val width: Int,
        val height: Int,
        val csd: ByteArray
    )

    @Throws(IOException::class)
    fun writePacket(
        out: DataOutputStream,
        type: Byte,
        flags: Byte,
        timestampUs: Long,
        payload: ByteArray
    ) {
        out.writeInt(MAGIC)
        out.writeByte(VERSION.toInt())
        out.writeByte(type.toInt())
        out.writeByte(flags.toInt())
        out.writeByte(0) // reserved
        out.writeLong(timestampUs)
        out.writeInt(payload.size)
        if (payload.isNotEmpty()) {
            out.write(payload)
        }
        out.flush()
    }

    fun buildConfigPayload(width: Int, height: Int, csd: ByteArray): ByteArray {
        val buf = ByteBuffer.allocate(12 + csd.size)
        buf.putInt(width)
        buf.putInt(height)
        buf.putInt(csd.size)
        buf.put(csd)
        return buf.array()
    }

    fun parseConfigPayload(payload: ByteArray): ConfigData? {
        if (payload.size < 12) return null
        val buf = ByteBuffer.wrap(payload)
        val width = buf.int
        val height = buf.int
        val csdLen = buf.int
        if (width <= 0 || height <= 0 || csdLen < 0 || csdLen > payload.size - 12) {
            return null
        }
        val csd = ByteArray(csdLen)
        if (csdLen > 0) {
            buf.get(csd)
        }
        return ConfigData(width, height, csd)
    }

    @Throws(IOException::class)
    fun readPacket(input: DataInputStream): Packet? {
        val magic = try {
            input.readInt()
        } catch (_: EOFException) {
            return null
        }
        if (magic != MAGIC) {
            throw IOException("Header paket tidak valid (magic=0x${magic.toString(16)})")
        }
        val version = input.readByte()
        if (version != VERSION) {
            throw IOException("Versi protokol tidak didukung: $version")
        }
        val type = input.readByte()
        val flags = input.readByte()
        input.readByte() // reserved
        val timestampUs = input.readLong()
        val payloadSize = input.readInt()
        if (payloadSize < 0 || payloadSize > MAX_PAYLOAD_BYTES) {
            throw IOException("Ukuran payload tidak wajar: $payloadSize")
        }
        val payload = ByteArray(payloadSize)
        if (payloadSize > 0) {
            input.readFully(payload)
        }
        return Packet(type, flags, timestampUs, payload)
    }
}
