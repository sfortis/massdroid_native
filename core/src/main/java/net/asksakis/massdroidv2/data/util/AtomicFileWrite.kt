package net.asksakis.massdroidv2.data.util

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Replaces the content of this file with [text] in one step.
 *
 * The text is written to a temporary file next to this one, flushed to the disk and renamed over
 * it, so a process killed in the middle leaves the old content and never half of the new one.
 */
@Throws(IOException::class)
internal fun File.replaceTextAtomically(text: String) {
    parentFile?.mkdirs()
    val tmp = File(parentFile, "$name.tmp")
    FileOutputStream(tmp).use { out ->
        out.write(text.toByteArray(Charsets.UTF_8))
        out.fd.sync()
    }
    if (!tmp.renameTo(this)) throw IOException("cannot replace $name")
}

/**
 * Moves this file to `<name>.corrupt`, over an earlier one, and returns where it went. For a file
 * whose content cannot be parsed: it is kept for inspection and is never overwritten.
 */
@Throws(IOException::class)
internal fun File.moveAsideAsCorrupt(): File {
    val aside = File(parentFile, "$name.corrupt")
    aside.delete()
    if (!renameTo(aside)) throw IOException("cannot move the unreadable $name aside")
    return aside
}
