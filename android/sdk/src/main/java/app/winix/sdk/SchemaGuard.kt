package app.winix.sdk

import java.io.File
import java.io.RandomAccessFile

internal object SchemaGuard {
    private const val MAGIC = "SQLite format 3\u0000"

    fun safe(file: File): Boolean = runCatching { mainSafe(file) && walSafe(File(file.path + "-wal")) }.getOrDefault(true)

    private fun mainSafe(file: File): Boolean {
        if (!file.isFile || file.length() < 100) return true
        RandomAccessFile(file, "r").use { raf ->
            val header = ByteArray(100)
            raf.readFully(header)
            if (String(header, 0, 16, Charsets.ISO_8859_1) != MAGIC) return true
            val pageSize = pageSize(u16(header, 16)) ?: return true
            val reserved = header[20].toInt() and 0xff
            val page = ByteArray(minOf(pageSize.toLong(), raf.length()).toInt())
            raf.seek(0)
            raf.readFully(page)
            return pageOneSafe(page, pageSize, reserved)
        }
    }

    private fun walSafe(file: File): Boolean {
        if (!file.isFile || file.length() < 32) return true
        RandomAccessFile(file, "r").use { raf ->
            val header = ByteArray(32)
            raf.readFully(header)
            val magic = u32(header, 0)
            if (magic != 0x377f0682L && magic != 0x377f0683L) return true
            val pageSize = pageSize(u32(header, 8).toInt()) ?: return true
            val salt1 = u32(header, 16)
            val salt2 = u32(header, 20)
            val frame = ByteArray(24)
            var offset = 32L
            while (offset + 24 + pageSize <= raf.length()) {
                raf.seek(offset)
                raf.readFully(frame)
                if (u32(frame, 8) != salt1 || u32(frame, 12) != salt2) break
                if (u32(frame, 0) == 1L) {
                    val page = ByteArray(pageSize)
                    raf.readFully(page)
                    val reserved = if (String(page, 0, 16, Charsets.ISO_8859_1) == MAGIC) page[20].toInt() and 0xff else 0
                    if (!pageOneSafe(page, pageSize, reserved)) return false
                }
                offset += 24 + pageSize
            }
            return true
        }
    }

    private fun pageSize(raw: Int): Int? {
        val size = if (raw == 1) 65536 else raw
        return size.takeIf { it in 512..65536 && it and (it - 1) == 0 }
    }

    private fun pageOneSafe(page: ByteArray, pageSize: Int, reserved: Int): Boolean {
        if (page.size < 108) return false
        if (page[100].toInt() and 0xff != 13) return false
        val cells = u16(page, 103)
        val usable = pageSize - reserved
        if (usable < 480 || 108 + cells * 2 > page.size) return false
        for (index in 0 until cells) {
            val pointer = u16(page, 108 + index * 2)
            if (pointer < 108 + cells * 2 || pointer >= page.size) return false
            if (!cellSafe(page, pointer, usable)) return false
        }
        return true
    }

    private fun cellSafe(page: ByteArray, start: Int, usable: Int): Boolean {
        val (payload, afterPayload) = varint(page, start) ?: return false
        val (_, recordStart) = varint(page, afterPayload) ?: return false
        if (payload < 0 || payload > 1_000_000) return false
        val maxLocal = usable - 35
        val local = if (payload <= maxLocal) payload.toInt() else {
            val minLocal = (usable - 12) * 32 / 255 - 23
            val surplus = minLocal + ((payload - minLocal) % (usable - 4)).toInt()
            if (surplus <= maxLocal) surplus else minLocal
        }
        val end = minOf(page.size, recordStart + local)
        val (headerSize, typesStart) = varint(page, recordStart) ?: return false
        if (headerSize < 1 || recordStart + headerSize > end) return false
        var cursor = typesStart
        var value = recordStart + headerSize.toInt()
        while (cursor < recordStart + headerSize) {
            val (type, next) = varint(page, cursor) ?: return false
            cursor = next
            val length = when {
                type == 10L || type == 11L -> return false
                type in 0L..4L -> longArrayOf(0, 1, 2, 3, 4)[type.toInt()]
                type == 5L -> 6L
                type == 6L || type == 7L -> 8L
                type == 8L || type == 9L -> 0L
                type >= 12 -> (type - 12) / 2
                else -> return false
            }
            if (type >= 13 && type % 2 == 1L) {
                val stop = minOf(end.toLong(), value + length).toInt()
                for (position in value until stop) if (page[position].toInt() and 0x80 != 0) return false
            }
            value = (value + length).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
        return true
    }

    private fun varint(bytes: ByteArray, start: Int): Pair<Long, Int>? {
        var result = 0L
        for (index in 0 until 9) {
            if (start + index >= bytes.size) return null
            val byte = bytes[start + index].toInt() and 0xff
            if (index == 8) return ((result shl 8) or byte.toLong()) to start + 9
            result = (result shl 7) or (byte and 0x7f).toLong()
            if (byte and 0x80 == 0) return result to start + index + 1
        }
        return null
    }

    private fun u16(bytes: ByteArray, at: Int) = ((bytes[at].toInt() and 0xff) shl 8) or (bytes[at + 1].toInt() and 0xff)

    private fun u32(bytes: ByteArray, at: Int) =
        ((bytes[at].toLong() and 0xff) shl 24) or ((bytes[at + 1].toLong() and 0xff) shl 16) or ((bytes[at + 2].toLong() and 0xff) shl 8) or (bytes[at + 3].toLong() and 0xff)
}
