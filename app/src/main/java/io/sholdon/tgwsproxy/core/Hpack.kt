package io.sholdon.tgwsproxy.core

import java.io.ByteArrayOutputStream

internal class HpackException(message: String) : Exception(message)

internal val HPACK_STATIC_TABLE: List<Pair<String, String>> = listOf(
        ":authority" to "",
        ":method" to "GET",
        ":method" to "POST",
        ":path" to "/",
        ":path" to "/index.html",
        ":scheme" to "http",
        ":scheme" to "https",
        ":status" to "200",
        ":status" to "204",
        ":status" to "206",
        ":status" to "304",
        ":status" to "400",
        ":status" to "404",
        ":status" to "500",
        "accept-charset" to "",
        "accept-encoding" to "gzip, deflate",
        "accept-language" to "",
        "accept-ranges" to "",
        "accept" to "",
        "access-control-allow-origin" to "",
        "age" to "",
        "allow" to "",
        "authorization" to "",
        "cache-control" to "",
        "content-disposition" to "",
        "content-encoding" to "",
        "content-language" to "",
        "content-length" to "",
        "content-location" to "",
        "content-range" to "",
        "content-type" to "",
        "cookie" to "",
        "date" to "",
        "etag" to "",
        "expect" to "",
        "expires" to "",
        "from" to "",
        "host" to "",
        "if-match" to "",
        "if-modified-since" to "",
        "if-none-match" to "",
        "if-range" to "",
        "if-unmodified-since" to "",
        "last-modified" to "",
        "link" to "",
        "location" to "",
        "max-forwards" to "",
        "proxy-authenticate" to "",
        "proxy-authorization" to "",
        "range" to "",
        "referer" to "",
        "refresh" to "",
        "retry-after" to "",
        "server" to "",
        "set-cookie" to "",
        "strict-transport-security" to "",
        "transfer-encoding" to "",
        "user-agent" to "",
        "vary" to "",
        "via" to "",
        "www-authenticate" to "",
)

class HpackDecoder {
    private val dynamicTable = ArrayDeque<Pair<String, String>>()
    private var dynamicSize = 0
    private var maxSize = 4096

    fun decode(block: ByteArray): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        var pos = 0
        while (pos < block.size) {
            val b = block[pos].toInt() and 0xFF
            when {
                (b and 0x80) != 0 -> {
                    val r = readInt(block, pos, 7)
                    pos = r.second
                    out.add(lookup(r.first))
                }
                (b and 0xC0) == 0x40 -> {
                    val idxRes = readInt(block, pos, 6)
                    var p = idxRes.second
                    val name: String
                    if (idxRes.first == 0) {
                        val s = readString(block, p)
                        name = s.first
                        p = s.second
                    } else {
                        name = lookupName(idxRes.first)
                    }
                    val valRes = readString(block, p)
                    val value = valRes.first
                    p = valRes.second
                    out.add(name to value)
                    insert(name, value)
                    pos = p
                }
                (b and 0xE0) == 0x20 -> {
                    val r = readInt(block, pos, 5)
                    pos = r.second
                    if (r.first < 0) throw HpackException("negative dynamic table size")
                    maxSize = r.first
                    evict()
                }
                else -> {
                    val idxRes = readInt(block, pos, 4)
                    var p = idxRes.second
                    val name: String
                    if (idxRes.first == 0) {
                        val s = readString(block, p)
                        name = s.first
                        p = s.second
                    } else {
                        name = lookupName(idxRes.first)
                    }
                    val valRes = readString(block, p)
                    val value = valRes.first
                    p = valRes.second
                    out.add(name to value)
                    pos = p
                }
            }
        }
        return out
    }

    private fun lookup(index: Int): Pair<String, String> {
        if (index <= 0) throw HpackException("invalid header index $index")
        if (index <= HPACK_STATIC_TABLE.size) return HPACK_STATIC_TABLE[index - 1]
        val di = index - HPACK_STATIC_TABLE.size - 1
        if (di < 0 || di >= dynamicTable.size) throw HpackException("header index out of range $index")
        return dynamicTable[di]
    }

    private fun lookupName(index: Int): String = lookup(index).first

    private fun insert(name: String, value: String) {
        val size = 32 + name.length + value.length
        if (size > maxSize) {
            dynamicTable.clear()
            dynamicSize = 0
            return
        }
        dynamicTable.addFirst(name to value)
        dynamicSize += size
        evict()
    }

    private fun evict() {
        while (dynamicSize > maxSize && dynamicTable.isNotEmpty()) {
            val last = dynamicTable.removeLast()
            dynamicSize -= 32 + last.first.length + last.second.length
        }
    }

    private fun readInt(block: ByteArray, start: Int, prefixBits: Int): Pair<Int, Int> {
        if (start >= block.size) throw HpackException("truncated integer")
        val mask = (1 shl prefixBits) - 1
        var value = (block[start].toInt() and 0xFF) and mask
        var pos = start + 1
        if (value < mask) return value to pos
        var shift = 0
        var accumulated = value.toLong()
        while (true) {
            if (pos >= block.size) throw HpackException("truncated integer")
            if (shift > 28) throw HpackException("integer overflow")
            val octet = block[pos].toInt() and 0xFF
            pos++
            accumulated += (octet and 0x7F).toLong() shl shift
            if (accumulated > Int.MAX_VALUE) throw HpackException("integer overflow")
            shift += 7
            if ((octet and 0x80) == 0) break
        }
        return accumulated.toInt() to pos
    }

    private fun readString(block: ByteArray, start: Int): Pair<String, Int> {
        if (start >= block.size) throw HpackException("truncated string")
        val huffman = (block[start].toInt() and 0x80) != 0
        val r = readInt(block, start, 7)
        val len = r.first
        val pos = r.second
        if (len < 0 || pos + len > block.size || pos + len < pos) throw HpackException("truncated string")
        val data = block.copyOfRange(pos, pos + len)
        val s = if (huffman) HpackHuffman.decode(data) else String(data, Charsets.ISO_8859_1)
        return s to (pos + len)
    }
}

class HpackEncoder {
    private val nameIndex = HashMap<String, Int>()
    private val exactIndex = HashMap<Pair<String, String>, Int>()

    init {
        for (i in HPACK_STATIC_TABLE.indices) {
            val (n, v) = HPACK_STATIC_TABLE[i]
            if (!nameIndex.containsKey(n)) nameIndex[n] = i + 1
            exactIndex[n to v] = i + 1
        }
    }

    fun encode(headers: List<Pair<String, String>>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((name, value) in headers) {
            val exact = exactIndex[name to value]
            if (exact != null) {
                writeInt(out, 0x80, 7, exact)
                continue
            }
            val nameIdx = nameIndex[name]
            if (nameIdx != null) {
                writeInt(out, 0x00, 4, nameIdx)
            } else {
                out.write(0x00)
                writeString(out, name)
            }
            writeString(out, value)
        }
        return out.toByteArray()
    }

    private fun writeInt(out: ByteArrayOutputStream, firstMask: Int, prefixBits: Int, value: Int) {
        val maxPrefix = (1 shl prefixBits) - 1
        if (value < maxPrefix) {
            out.write(firstMask or value)
            return
        }
        out.write(firstMask or maxPrefix)
        var rem = value - maxPrefix
        while (rem >= 128) {
            out.write((rem and 0x7F) or 0x80)
            rem = rem ushr 7
        }
        out.write(rem)
    }

    private fun writeString(out: ByteArrayOutputStream, s: String) {
        val bytes = s.toByteArray(Charsets.ISO_8859_1)
        writeInt(out, 0x00, 7, bytes.size)
        out.write(bytes)
    }
}

internal object HpackHuffman {
    private val CODES = intArrayOf(
        0x00001FF8.toInt(), 0x007FFFD8.toInt(), 0x0FFFFFE2.toInt(), 0x0FFFFFE3.toInt(), 0x0FFFFFE4.toInt(), 0x0FFFFFE5.toInt(), 0x0FFFFFE6.toInt(), 0x0FFFFFE7.toInt(), 0x0FFFFFE8.toInt(), 0x00FFFFEA.toInt(), 0x3FFFFFFC.toInt(), 0x0FFFFFE9.toInt(), 0x0FFFFFEA.toInt(), 0x3FFFFFFD.toInt(), 0x0FFFFFEB.toInt(), 0x0FFFFFEC.toInt(),
        0x0FFFFFED.toInt(), 0x0FFFFFEE.toInt(), 0x0FFFFFEF.toInt(), 0x0FFFFFF0.toInt(), 0x0FFFFFF1.toInt(), 0x0FFFFFF2.toInt(), 0x3FFFFFFE.toInt(), 0x0FFFFFF3.toInt(), 0x0FFFFFF4.toInt(), 0x0FFFFFF5.toInt(), 0x0FFFFFF6.toInt(), 0x0FFFFFF7.toInt(), 0x0FFFFFF8.toInt(), 0x0FFFFFF9.toInt(), 0x0FFFFFFA.toInt(), 0x0FFFFFFB.toInt(),
        0x00000014.toInt(), 0x000003F8.toInt(), 0x000003F9.toInt(), 0x00000FFA.toInt(), 0x00001FF9.toInt(), 0x00000015.toInt(), 0x000000F8.toInt(), 0x000007FA.toInt(), 0x000003FA.toInt(), 0x000003FB.toInt(), 0x000000F9.toInt(), 0x000007FB.toInt(), 0x000000FA.toInt(), 0x00000016.toInt(), 0x00000017.toInt(), 0x00000018.toInt(),
        0x00000000.toInt(), 0x00000001.toInt(), 0x00000002.toInt(), 0x00000019.toInt(), 0x0000001A.toInt(), 0x0000001B.toInt(), 0x0000001C.toInt(), 0x0000001D.toInt(), 0x0000001E.toInt(), 0x0000001F.toInt(), 0x0000005C.toInt(), 0x000000FB.toInt(), 0x00007FFC.toInt(), 0x00000020.toInt(), 0x00000FFB.toInt(), 0x000003FC.toInt(),
        0x00001FFA.toInt(), 0x00000021.toInt(), 0x0000005D.toInt(), 0x0000005E.toInt(), 0x0000005F.toInt(), 0x00000060.toInt(), 0x00000061.toInt(), 0x00000062.toInt(), 0x00000063.toInt(), 0x00000064.toInt(), 0x00000065.toInt(), 0x00000066.toInt(), 0x00000067.toInt(), 0x00000068.toInt(), 0x00000069.toInt(), 0x0000006A.toInt(),
        0x0000006B.toInt(), 0x0000006C.toInt(), 0x0000006D.toInt(), 0x0000006E.toInt(), 0x0000006F.toInt(), 0x00000070.toInt(), 0x00000071.toInt(), 0x00000072.toInt(), 0x000000FC.toInt(), 0x00000073.toInt(), 0x000000FD.toInt(), 0x00001FFB.toInt(), 0x0007FFF0.toInt(), 0x00001FFC.toInt(), 0x00003FFC.toInt(), 0x00000022.toInt(),
        0x00007FFD.toInt(), 0x00000003.toInt(), 0x00000023.toInt(), 0x00000004.toInt(), 0x00000024.toInt(), 0x00000005.toInt(), 0x00000025.toInt(), 0x00000026.toInt(), 0x00000027.toInt(), 0x00000006.toInt(), 0x00000074.toInt(), 0x00000075.toInt(), 0x00000028.toInt(), 0x00000029.toInt(), 0x0000002A.toInt(), 0x00000007.toInt(),
        0x0000002B.toInt(), 0x00000076.toInt(), 0x0000002C.toInt(), 0x00000008.toInt(), 0x00000009.toInt(), 0x0000002D.toInt(), 0x00000077.toInt(), 0x00000078.toInt(), 0x00000079.toInt(), 0x0000007A.toInt(), 0x0000007B.toInt(), 0x00007FFE.toInt(), 0x000007FC.toInt(), 0x00003FFD.toInt(), 0x00001FFD.toInt(), 0x0FFFFFFC.toInt(),
        0x000FFFE6.toInt(), 0x003FFFD2.toInt(), 0x000FFFE7.toInt(), 0x000FFFE8.toInt(), 0x003FFFD3.toInt(), 0x003FFFD4.toInt(), 0x003FFFD5.toInt(), 0x007FFFD9.toInt(), 0x003FFFD6.toInt(), 0x007FFFDA.toInt(), 0x007FFFDB.toInt(), 0x007FFFDC.toInt(), 0x007FFFDD.toInt(), 0x007FFFDE.toInt(), 0x00FFFFEB.toInt(), 0x007FFFDF.toInt(),
        0x00FFFFEC.toInt(), 0x00FFFFED.toInt(), 0x003FFFD7.toInt(), 0x007FFFE0.toInt(), 0x00FFFFEE.toInt(), 0x007FFFE1.toInt(), 0x007FFFE2.toInt(), 0x007FFFE3.toInt(), 0x007FFFE4.toInt(), 0x001FFFDC.toInt(), 0x003FFFD8.toInt(), 0x007FFFE5.toInt(), 0x003FFFD9.toInt(), 0x007FFFE6.toInt(), 0x007FFFE7.toInt(), 0x00FFFFEF.toInt(),
        0x003FFFDA.toInt(), 0x001FFFDD.toInt(), 0x000FFFE9.toInt(), 0x003FFFDB.toInt(), 0x003FFFDC.toInt(), 0x007FFFE8.toInt(), 0x007FFFE9.toInt(), 0x001FFFDE.toInt(), 0x007FFFEA.toInt(), 0x003FFFDD.toInt(), 0x003FFFDE.toInt(), 0x00FFFFF0.toInt(), 0x001FFFDF.toInt(), 0x003FFFDF.toInt(), 0x007FFFEB.toInt(), 0x007FFFEC.toInt(),
        0x001FFFE0.toInt(), 0x001FFFE1.toInt(), 0x003FFFE0.toInt(), 0x001FFFE2.toInt(), 0x007FFFED.toInt(), 0x003FFFE1.toInt(), 0x007FFFEE.toInt(), 0x007FFFEF.toInt(), 0x000FFFEA.toInt(), 0x003FFFE2.toInt(), 0x003FFFE3.toInt(), 0x003FFFE4.toInt(), 0x007FFFF0.toInt(), 0x003FFFE5.toInt(), 0x003FFFE6.toInt(), 0x007FFFF1.toInt(),
        0x03FFFFE0.toInt(), 0x03FFFFE1.toInt(), 0x000FFFEB.toInt(), 0x0007FFF1.toInt(), 0x003FFFE7.toInt(), 0x007FFFF2.toInt(), 0x003FFFE8.toInt(), 0x01FFFFEC.toInt(), 0x03FFFFE2.toInt(), 0x03FFFFE3.toInt(), 0x03FFFFE4.toInt(), 0x07FFFFDE.toInt(), 0x07FFFFDF.toInt(), 0x03FFFFE5.toInt(), 0x00FFFFF1.toInt(), 0x01FFFFED.toInt(),
        0x0007FFF2.toInt(), 0x001FFFE3.toInt(), 0x03FFFFE6.toInt(), 0x07FFFFE0.toInt(), 0x07FFFFE1.toInt(), 0x03FFFFE7.toInt(), 0x07FFFFE2.toInt(), 0x00FFFFF2.toInt(), 0x001FFFE4.toInt(), 0x001FFFE5.toInt(), 0x03FFFFE8.toInt(), 0x03FFFFE9.toInt(), 0x0FFFFFFD.toInt(), 0x07FFFFE3.toInt(), 0x07FFFFE4.toInt(), 0x07FFFFE5.toInt(),
        0x000FFFEC.toInt(), 0x00FFFFF3.toInt(), 0x000FFFED.toInt(), 0x001FFFE6.toInt(), 0x003FFFE9.toInt(), 0x001FFFE7.toInt(), 0x001FFFE8.toInt(), 0x007FFFF3.toInt(), 0x003FFFEA.toInt(), 0x003FFFEB.toInt(), 0x01FFFFEE.toInt(), 0x01FFFFEF.toInt(), 0x00FFFFF4.toInt(), 0x00FFFFF5.toInt(), 0x03FFFFEA.toInt(), 0x007FFFF4.toInt(),
        0x03FFFFEB.toInt(), 0x07FFFFE6.toInt(), 0x03FFFFEC.toInt(), 0x03FFFFED.toInt(), 0x07FFFFE7.toInt(), 0x07FFFFE8.toInt(), 0x07FFFFE9.toInt(), 0x07FFFFEA.toInt(), 0x07FFFFEB.toInt(), 0x0FFFFFFE.toInt(), 0x07FFFFEC.toInt(), 0x07FFFFED.toInt(), 0x07FFFFEE.toInt(), 0x07FFFFEF.toInt(), 0x07FFFFF0.toInt(), 0x03FFFFEE.toInt(),
        0x3FFFFFFF.toInt(),
    )
    private val LENGTHS = intArrayOf(
        13, 23, 28, 28, 28, 28, 28, 28, 28, 24, 30, 28, 28, 30, 28, 28,
        28, 28, 28, 28, 28, 28, 30, 28, 28, 28, 28, 28, 28, 28, 28, 28,
        6, 10, 10, 12, 13, 6, 8, 11, 10, 10, 8, 11, 8, 6, 6, 6,
        5, 5, 5, 6, 6, 6, 6, 6, 6, 6, 7, 8, 15, 6, 12, 10,
        13, 6, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7,
        7, 7, 7, 7, 7, 7, 7, 7, 8, 7, 8, 13, 19, 13, 14, 6,
        15, 5, 6, 5, 6, 5, 6, 6, 6, 5, 7, 7, 6, 6, 6, 5,
        6, 7, 6, 5, 5, 6, 7, 7, 7, 7, 7, 15, 11, 14, 13, 28,
        20, 22, 20, 20, 22, 22, 22, 23, 22, 23, 23, 23, 23, 23, 24, 23,
        24, 24, 22, 23, 24, 23, 23, 23, 23, 21, 22, 23, 22, 23, 23, 24,
        22, 21, 20, 22, 22, 23, 23, 21, 23, 22, 22, 24, 21, 22, 23, 23,
        21, 21, 22, 21, 23, 22, 23, 23, 20, 22, 22, 22, 23, 22, 22, 23,
        26, 26, 20, 19, 22, 23, 22, 25, 26, 26, 26, 27, 27, 26, 24, 25,
        19, 21, 26, 27, 27, 26, 27, 24, 21, 21, 26, 26, 28, 27, 27, 27,
        20, 24, 20, 21, 22, 21, 21, 23, 22, 22, 25, 25, 24, 24, 26, 23,
        26, 27, 26, 26, 27, 27, 27, 27, 27, 28, 27, 27, 27, 27, 27, 26,
        30,
    )

    private val ch0: IntArray
    private val ch1: IntArray
    private val sym: IntArray

    init {
        var cap = 1024
        var c0 = IntArray(cap) { -1 }
        var c1 = IntArray(cap) { -1 }
        var sy = IntArray(cap) { -1 }
        var nodes = 1
        fun newNode(): Int {
            if (nodes >= cap) {
                cap *= 2
                c0 = c0.copyOf(cap).also { for (i in nodes until cap) it[i] = -1 }
                c1 = c1.copyOf(cap).also { for (i in nodes until cap) it[i] = -1 }
                sy = sy.copyOf(cap).also { for (i in nodes until cap) it[i] = -1 }
            }
            return nodes++
        }
        for (symbol in 0..256) {
            val code = CODES[symbol]
            val len = LENGTHS[symbol]
            var node = 0
            for (i in len - 1 downTo 0) {
                val bit = (code ushr i) and 1
                if (bit == 0) {
                    if (c0[node] < 0) c0[node] = newNode()
                    node = c0[node]
                } else {
                    if (c1[node] < 0) c1[node] = newNode()
                    node = c1[node]
                }
            }
            sy[node] = symbol
        }
        ch0 = c0
        ch1 = c1
        sym = sy
    }

    fun decode(data: ByteArray): String {
        if (data.isEmpty()) return ""
        val out = ByteArray(data.size * 2 + 16)
        var outLen = 0
        var node = 0
        var sinceLast = 0
        var allOnes = true
        for (byte in data) {
            val b = byte.toInt() and 0xFF
            for (i in 7 downTo 0) {
                val bit = (b ushr i) and 1
                node = if (bit == 0) ch0[node] else ch1[node]
                if (node < 0) throw HpackException("invalid huffman code")
                sinceLast++
                if (bit == 0) allOnes = false
                val symbol = sym[node]
                if (symbol >= 0) {
                    if (symbol == 256) throw HpackException("huffman EOS symbol")
                    if (outLen >= out.size) throw HpackException("huffman output overflow")
                    out[outLen++] = symbol.toByte()
                    node = 0
                    sinceLast = 0
                    allOnes = true
                }
            }
        }
        if (node != 0) {
            if (!allOnes || sinceLast > 7) throw HpackException("invalid huffman padding")
        }
        return String(out, 0, outLen, Charsets.ISO_8859_1)
    }
}
