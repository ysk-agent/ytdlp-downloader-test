package dev.moriya.ytdltest

import java.io.File
import java.io.RandomAccessFile

/** Minimal MP4 metadata editor (v0.1.9): inserts three items into
 * moov/udta/meta/ilst of a completed download --
 *   ©nam  the video title,
 *   ©ART  the channel name (players surface it as the artist),
 *   ----  a freeform item (mean "dev.moriya.ytdltest", name
 *         "meta.json") carrying the full metadata record as one
 *         JSON string, per Yosuke's "embed it all as JSON" call.
 *
 * No ffmpeg in the app, so this edits the box tree directly: the
 * moov box is rebuilt in memory with the ilst chain created or
 * extended, and when moov sits before mdat every stco/co64 chunk
 * offset is shifted by the moov size delta. The result is written
 * to a temp file and verified (top-level box walk must end exactly
 * at EOF, and the embedded JSON must read back byte-identical)
 * before it replaces the original. Any structural surprise throws,
 * and the caller falls back to publishing the untagged file --
 * tagging is best-effort, publishing must not depend on it. */
object Mp4Meta {

    private const val MEAN = "dev.moriya.ytdltest"
    private const val NAME = "meta.json"
    private const val MAX_MOOV = 32L * 1024 * 1024

    private class Box(val type: String, val start: Int, val size: Int, val header: Int) {
        val end get() = start + size
        val body get() = start + header
    }

    fun embed(file: File, title: String?, artist: String?, json: String) {
        val len = file.length()
        require(len > 8) { "file too small" }
        RandomAccessFile(file, "r").use { raf ->
            val top = walkFile(raf, len)
            val moov = top.firstOrNull { it.type == "moov" }
                ?: throw IllegalStateException("no moov")
            val mdat = top.firstOrNull { it.type == "mdat" }
                ?: throw IllegalStateException("no mdat")
            require(moov.size <= MAX_MOOV) { "moov too large: ${moov.size}" }
            require(moov.header == 8) { "largesize moov unsupported" }
            val moovBytes = ByteArray(moov.size)
            raf.seek(moov.start.toLong())
            raf.readFully(moovBytes)

            val newMoov = insertMetadata(moovBytes, title, artist, json)
            if (newMoov == null) return // already tagged; nothing to do
            val delta = newMoov.size - moovBytes.size
            if (delta != 0 && moov.start < mdat.start) {
                patchChunkOffsets(newMoov, delta)
            }

            val tmp = File(file.parentFile, file.name + ".meta.tmp")
            try {
                RandomAccessFile(tmp, "rw").use { out ->
                    out.setLength(0)
                    copyRange(raf, out, 0L, moov.start.toLong())
                    out.write(newMoov)
                    copyRange(raf, out, moov.end.toLong(), len)
                }
                verify(tmp, json)
                check(tmp.renameTo(file)) { "rename failed" }
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }
    }

    // -- box walking ---------------------------------------------------

    private fun u32(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFF) shl 24) or ((b[off + 1].toLong() and 0xFF) shl 16) or
            ((b[off + 2].toLong() and 0xFF) shl 8) or (b[off + 3].toLong() and 0xFF)

    private fun u64(b: ByteArray, off: Int): Long = (u32(b, off) shl 32) or u32(b, off + 4)

    private fun typeAt(b: ByteArray, off: Int): String =
        String(b, off, 4, Charsets.ISO_8859_1)

    /** Walks boxes in buf[from, to); offsets in the result are
     * absolute within buf. Throws on malformed sizes. */
    private fun walk(b: ByteArray, from: Int, to: Int): List<Box> {
        val out = mutableListOf<Box>()
        var pos = from
        while (pos + 8 <= to) {
            var size = u32(b, pos)
            var header = 8
            if (size == 1L) {
                size = u64(b, pos + 8); header = 16
            } else if (size == 0L) {
                size = (to - pos).toLong()
            }
            require(size >= header && pos + size <= to) { "bad box at $pos" }
            out.add(Box(typeAt(b, pos + 4), pos, size.toInt(), header))
            pos += size.toInt()
        }
        require(pos == to) { "box walk did not end cleanly: $pos != $to" }
        return out
    }

    private fun walkFile(raf: RandomAccessFile, len: Long): List<Box> {
        val out = mutableListOf<Box>()
        var pos = 0L
        val hdr = ByteArray(16)
        while (pos + 8 <= len) {
            raf.seek(pos)
            raf.readFully(hdr, 0, 8)
            var size = u32(hdr, 0)
            var header = 8
            if (size == 1L) {
                raf.readFully(hdr, 8, 8)
                size = u64(hdr, 8); header = 16
            } else if (size == 0L) {
                size = len - pos
            }
            require(size >= header && pos + size <= len) { "bad top box at $pos" }
            out.add(
                Box(
                    String(hdr, 4, 4, Charsets.ISO_8859_1),
                    pos.toInt(), size.toInt(), header
                )
            )
            pos += size
        }
        require(pos == len) { "top walk did not end at EOF" }
        return out
    }

    // -- construction --------------------------------------------------

    private fun box(type: String, body: ByteArray): ByteArray {
        val out = ByteArray(8 + body.size)
        writeU32(out, 0, (8 + body.size).toLong())
        type.toByteArray(Charsets.ISO_8859_1).copyInto(out, 4)
        body.copyInto(out, 8)
        return out
    }

    private fun writeU32(b: ByteArray, off: Int, v: Long) {
        b[off] = (v shr 24).toByte(); b[off + 1] = (v shr 16).toByte()
        b[off + 2] = (v shr 8).toByte(); b[off + 3] = v.toByte()
    }

    private fun writeU64(b: ByteArray, off: Int, v: Long) {
        writeU32(b, off, v shr 32); writeU32(b, off + 4, v)
    }

    /** An ilst data atom: type indicator 1 (UTF-8) + locale 0. */
    private fun dataAtom(text: String): ByteArray {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val body = ByteArray(8 + bytes.size)
        writeU32(body, 0, 1)
        writeU32(body, 4, 0)
        bytes.copyInto(body, 8)
        return box("data", body)
    }

    private fun textItem(type: String, text: String): ByteArray =
        box(type, dataAtom(text))

    private fun freeformItem(json: String): ByteArray {
        fun rawBox(type: String, text: String): ByteArray {
            val t = text.toByteArray(Charsets.UTF_8)
            val body = ByteArray(4 + t.size)
            t.copyInto(body, 4)
            return box(type, body)
        }
        val body = concat(rawBox("mean", MEAN), rawBox("name", NAME), dataAtom(json))
        return box("----", body)
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val out = ByteArray(parts.sumOf { it.size })
        var pos = 0
        for (p in parts) { p.copyInto(out, pos); pos += p.size }
        return out
    }

    private fun splice(b: ByteArray, start: Int, end: Int, replacement: ByteArray): ByteArray {
        val out = ByteArray(b.size - (end - start) + replacement.size)
        b.copyInto(out, 0, 0, start)
        replacement.copyInto(out, start)
        b.copyInto(out, start + replacement.size, end, b.size)
        return out
    }

    /** Returns the new moov bytes with our items in moov/udta/meta/ilst,
     * or null when everything we would add is already present. */
    private fun insertMetadata(
        moov: ByteArray, title: String?, artist: String?, json: String,
    ): ByteArray? {
        // Build the items we want, then subtract what already exists.
        val want = mutableListOf<Pair<String, ByteArray>>()
        if (!title.isNullOrBlank()) want.add("©nam" to textItem("©nam", title))
        if (!artist.isNullOrBlank()) want.add("©ART" to textItem("©ART", artist))
        want.add("----" to freeformItem(json))

        val moovBox = Box("moov", 0, moov.size, 8)
        val udta = walk(moov, moovBox.body, moovBox.end).firstOrNull { it.type == "udta" }
        val meta = udta?.let {
            walk(moov, it.body, it.end).firstOrNull { c -> c.type == "meta" }
        }
        // meta is a FullBox: children start 4 bytes after its header.
        val ilst = meta?.let {
            walk(moov, it.body + 4, it.end).firstOrNull { c -> c.type == "ilst" }
        }
        // Everything we rebuild uses 8-byte headers; a largesize box
        // anywhere on the path is out of scope -> bail to the caller.
        for (b in listOfNotNull(udta, meta, ilst)) {
            require(b.header == 8) { "largesize box on metadata path" }
        }

        val grown: ByteArray = when {
            udta == null -> {
                val newIlst = box("ilst", concat(*want.map { it.second }.toTypedArray()))
                splice(moov, moovBox.end, moovBox.end, box("udta", metaBox(newIlst)))
            }
            meta == null -> {
                val newIlst = box("ilst", concat(*want.map { it.second }.toTypedArray()))
                splice(moov, udta.end, udta.end, metaBox(newIlst))
            }
            ilst == null -> {
                val newIlst = box("ilst", concat(*want.map { it.second }.toTypedArray()))
                splice(moov, meta.end, meta.end, newIlst)
            }
            else -> {
                val existing = walk(moov, ilst.body, ilst.end)
                val existingTypes = existing.map { it.type }.toSet()
                val hasOurJson = existing.any {
                    it.type == "----" && freeformName(moov, it) == NAME
                }
                val toAdd = want.filter { (type, _) ->
                    when (type) {
                        "----" -> !hasOurJson
                        else -> type !in existingTypes
                    }
                }
                if (toAdd.isEmpty()) return null
                val addition = concat(*toAdd.map { it.second }.toTypedArray())
                val newBody = ByteArray((ilst.size - ilst.header) + addition.size)
                moov.copyInto(newBody, 0, ilst.body, ilst.end)
                addition.copyInto(newBody, ilst.size - ilst.header)
                splice(moov, ilst.start, ilst.end, box("ilst", newBody))
            }
        }

        // Ancestor size fields: insertions happen strictly inside
        // their ancestors (after the ancestor's own header), so the
        // ancestors' start offsets are unchanged in `grown` and only
        // their size fields need the total delta.
        val delta = grown.size - moov.size
        writeU32(grown, 0, grown.size.toLong())
        if (udta != null) writeU32(grown, udta.start, (udta.size + delta).toLong())
        if (meta != null) writeU32(grown, meta.start, (meta.size + delta).toLong())
        return grown
    }

    private fun freeformName(moov: ByteArray, freeform: Box): String? {
        return try {
            val nameBox = walk(moov, freeform.body, freeform.end)
                .firstOrNull { it.type == "name" } ?: return null
            String(moov, nameBox.body + 4, nameBox.size - nameBox.header - 4, Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }

    /** A complete meta box (FullBox) with the mandatory hdlr + ilst. */
    private fun metaBox(ilst: ByteArray): ByteArray {
        val hdlrBody = ByteArray(4 + 4 + 4 + 12 + 1)
        // version/flags 0, pre_defined 0, handler 'mdir', reserved 0s,
        // empty NUL-terminated name -- the standard meta hdlr shape.
        "mdir".toByteArray(Charsets.ISO_8859_1).copyInto(hdlrBody, 8)
        val hdlr = box("hdlr", hdlrBody)
        val body = ByteArray(4 + hdlr.size + ilst.size)
        hdlr.copyInto(body, 4)
        ilst.copyInto(body, 4 + hdlr.size)
        return box("meta", body)
    }

    // -- stco/co64 patching ---------------------------------------------

    private val CONTAINERS = setOf("moov", "trak", "mdia", "minf", "stbl", "edts", "dinf")

    private fun patchChunkOffsets(b: ByteArray, delta: Int) {
        fun recurse(from: Int, to: Int) {
            for (child in walk(b, from, to)) {
                when {
                    child.type in CONTAINERS -> recurse(child.body, child.end)
                    child.type == "stco" -> {
                        val count = u32(b, child.body + 4).toInt()
                        var off = child.body + 8
                        repeat(count) {
                            writeU32(b, off, u32(b, off) + delta)
                            off += 4
                        }
                    }
                    child.type == "co64" -> {
                        val count = u32(b, child.body + 4).toInt()
                        var off = child.body + 8
                        repeat(count) {
                            writeU64(b, off, u64(b, off) + delta)
                            off += 8
                        }
                    }
                }
            }
        }
        recurse(8, b.size)
    }

    // -- io helpers ------------------------------------------------------

    private fun copyRange(raf: RandomAccessFile, out: RandomAccessFile, from: Long, to: Long) {
        val buf = ByteArray(256 * 1024)
        var pos = from
        raf.seek(from)
        while (pos < to) {
            val n = raf.read(buf, 0, minOf(buf.size.toLong(), to - pos).toInt())
            if (n < 0) break
            out.write(buf, 0, n)
            pos += n
        }
    }

    private fun verify(file: File, json: String) {
        val len = file.length()
        RandomAccessFile(file, "r").use { raf ->
            val top = walkFile(raf, len)
            val moov = top.first { it.type == "moov" }
            val mdat = top.first { it.type == "mdat" }
            val bytes = ByteArray(moov.size)
            raf.seek(moov.start.toLong())
            raf.readFully(bytes)
            val udta = walk(bytes, 8, bytes.size).first { it.type == "udta" }
            val meta = walk(bytes, udta.body, udta.end).first { it.type == "meta" }
            val ilst = walk(bytes, meta.body + 4, meta.end).first { it.type == "ilst" }
            val ff = walk(bytes, ilst.body, ilst.end).first {
                it.type == "----" && freeformName(bytes, it) == NAME
            }
            val data = walk(bytes, ff.body, ff.end).first { it.type == "data" }
            val embedded = String(bytes, data.body + 8, data.size - data.header - 8, Charsets.UTF_8)
            check(embedded == json) { "embedded JSON mismatch" }
            // Every chunk offset must land inside the mdat payload.
            // This is what catches a wrong stco shift when moov was
            // moved: bounds alone would pass, landing in mdat does
            // not happen by accident.
            val payloadStart = (mdat.start + mdat.header).toLong()
            val payloadEnd = mdat.end.toLong()
            checkChunkOffsets(bytes, payloadStart, payloadEnd)
        }
    }

    private fun checkChunkOffsets(b: ByteArray, payloadStart: Long, payloadEnd: Long) {
        fun recurse(from: Int, to: Int) {
            for (child in walk(b, from, to)) {
                when {
                    child.type in CONTAINERS -> recurse(child.body, child.end)
                    child.type == "stco" -> {
                        val count = u32(b, child.body + 4).toInt()
                        var off = child.body + 8
                        repeat(count) {
                            val v = u32(b, off)
                            check(v >= payloadStart && v < payloadEnd) {
                                "stco entry $v outside mdat payload"
                            }
                            off += 4
                        }
                    }
                    child.type == "co64" -> {
                        val count = u32(b, child.body + 4).toInt()
                        var off = child.body + 8
                        repeat(count) {
                            val v = u64(b, off)
                            check(v >= payloadStart && v < payloadEnd) {
                                "co64 entry $v outside mdat payload"
                            }
                            off += 8
                        }
                    }
                }
            }
        }
        recurse(8, b.size)
    }
}
