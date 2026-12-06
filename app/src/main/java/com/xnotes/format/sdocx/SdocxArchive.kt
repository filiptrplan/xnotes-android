package com.xnotes.format.sdocx

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipException
import java.util.zip.ZipFile

/**
 * An open Samsung Notes `.sdocx` export: a ZIP holding `note.note` (note header, typed text and
 * the string table pen names point into), `pageIdInfo.dat` (page order), one `<UUID>.page` per
 * page, and `media/` with a manifest and the embedded files, PDFs among them.
 *
 * [open] parses everything the import uses into [note]; embedded files stay in the ZIP until
 * [openMedia] streams one.
 */
class SdocxArchive private constructor(private val zip: ZipFile, val note: SdocxNote) : Closeable {

    /** The embedded file bound as media [id], or null when the note has none such. */
    fun openMedia(id: Int): InputStream? {
        val name = note.media[id] ?: return null
        val entry = zip.getEntry("media/$name") ?: return null
        return zip.getInputStream(entry)
    }

    override fun close() = zip.close()

    companion object {
        /** Entries larger than this are refused rather than read into memory. */
        private const val MAX_ENTRY = 256L * 1024 * 1024

        /** Opens and parses [file]. Throws [SdocxFormatException] when it is not a readable `.sdocx`. */
        fun open(file: File): SdocxArchive {
            val zip = try {
                ZipFile(file)
            } catch (e: ZipException) {
                throw SdocxFormatException("not a ZIP archive", e)
            }
            try {
                return SdocxArchive(zip, parse(zip))
            } catch (e: Throwable) {
                zip.close()
                throw when (e) {
                    is SdocxFormatException -> e
                    is IOException -> e
                    is RuntimeException -> SdocxFormatException("unreadable note: ${e.message}", e)
                    else -> e
                }
            }
        }

        private fun parse(zip: ZipFile): SdocxNote {
            val noteBytes = read(zip, "note.note")
                ?: throw SdocxFormatException("no note.note: not a Samsung Notes file, or a locked note")
            val header = NoteHeader.decode(noteBytes)
            val order = read(zip, "pageIdInfo.dat")?.let(::pageOrder)
                ?: throw SdocxFormatException("no pageIdInfo.dat")
            val media = read(zip, "media/mediaInfo.dat")?.let(::mediaTable) ?: emptyMap()
            val pages = order.map { uuid ->
                val bytes = read(zip, "$uuid.page") ?: throw SdocxFormatException("missing page $uuid")
                try {
                    PageDecoder.decode(bytes, header.strings)
                } catch (e: SdocxFormatException) {
                    throw SdocxFormatException("page $uuid: ${e.message}", e)
                }
            }
            return SdocxNote(pages, media, header.title, header.body)
        }

        private fun read(zip: ZipFile, name: String): ByteArray? {
            val entry = zip.getEntry(name) ?: return null
            if (entry.size > MAX_ENTRY) throw SdocxFormatException("$name is ${entry.size} bytes")
            return zip.getInputStream(entry).use { it.readBytes() }
        }

        /** `pageIdInfo.dat`: the note's hash, then the page UUIDs in order, each with a hash. */
        internal fun pageOrder(buf: ByteArray): List<String> {
            val r = LeBytes(buf)
            r.skip(32)
            return List(r.u16()) { r.utf16().also { r.skip(32) } }
        }

        /**
         * `media/mediaInfo.dat`, bind id → file name. The current form starts with a version and
         * ends in `EOFX`, and sizes each record; for any other form, or a damaged one, the bind
         * id is taken from the `<id>@` prefix the app gives every media file name.
         */
        internal fun mediaTable(buf: ByteArray): Map<Int, String> {
            val out = HashMap<Int, String>()
            val sized = buf.size >= 4 && String(buf, buf.size - 4, 4, Charsets.US_ASCII) == "EOFX"
            if (sized) {
                runCatching {
                    val r = LeBytes(buf, 0, buf.size - 4)
                    r.skip(4) // version
                    repeat(r.u16()) {
                        val size = r.size()
                        val next = r.pos + size
                        val id = r.i32()
                        out[id] = r.utf16()
                        r.seek(next)
                    }
                }.onFailure { out.clear() }
            }
            return out
        }
    }
}

/** The parts of `note.note` the import uses: the pen-name string table and the typed text. */
internal class NoteHeader(val strings: Map<Int, String>, val title: String?, val body: String?) {
    companion object {
        private const val FIELD_STRINGS = 10

        fun decode(buf: ByteArray): NoteHeader {
            val r = LeBytes(buf)
            val flexOffset = r.size()
            r.mask() // properties
            val fields = r.mask()
            r.skip(4) // format version
            r.utf16() // note id
            r.skip(4 + 8 + 8 + 4 * 5) // revision, created, modified, size, padding, minimum version
            val titleSize = r.size()
            val titleStart = r.pos
            r.skip(titleSize)
            val bodySize = r.size()
            val bodyStart = r.pos
            r.skip(bodySize)
            val title = text(buf, titleStart, titleStart + titleSize)
            val body = text(buf, bodyStart, bodyStart + bodySize)
            r.seek(flexOffset)
            return NoteHeader(strings(r, fields), title, body)
        }

        /**
         * The string table (field 10). The fields before it are walked in bit order; when one
         * whose layout is not known is present, there is no table, and pen names are unknown.
         */
        private fun strings(r: LeBytes, fields: Long): Map<Int, String> = runCatching {
            if (!fields.bit(FIELD_STRINGS) || fields.bit(4) || fields.bit(5) || fields.bit(8)) return emptyMap()
            if (fields.bit(0)) r.utf16() // app name
            if (fields.bit(1)) { r.skip(8); r.utf16() } // app version
            if (fields.bit(2)) { r.utf16(); r.utf16(); r.utf16(); r.skip(4) } // author
            if (fields.bit(3)) r.skip(16) // location
            if (fields.bit(6)) r.utf16() // template URI
            if (fields.bit(7)) r.skip(4) // last edited page
            if (fields.bit(9)) r.skip(4 + 8) // last edited page image and time
            val size = r.size()
            val t = LeBytes(r.buf, r.pos, r.pos + size)
            if (size == 0) return emptyMap()
            val out = HashMap<Int, String>()
            repeat(t.u16()) { out[t.i32()] = t.utf16() }
            out
        }.getOrDefault(emptyMap())

        /** The text of a typed-text object (its type-7 frame's first field), or null if it has none. */
        private fun text(buf: ByteArray, start: Int, end: Int): String? = runCatching {
            val frame = Frame.chain(buf, start, end).firstOrNull { it.type == 7 } ?: return null
            if (!frame.fields.bit(0)) return null
            val r = LeBytes(buf, frame.flexStart, frame.end)
            r.skip(4) // size of the text payload
            r.utf16Long().trim().ifEmpty { null }
        }.getOrNull()
    }
}
