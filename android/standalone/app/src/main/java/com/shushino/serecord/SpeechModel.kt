package com.shushino.serecord

import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream

internal const val MODEL_DIR = "vosk-model-small-en-us-0.15"

// Publish only complete extractions. The archive is a checksum-pinned APK asset.
internal fun unpackSpeechModel(input: InputStream, target: File, checkActive: () -> Unit) {
    val stage = File(target.parentFile, MODEL_DIR + ".partial")
    if (stage.exists()) check(stage.deleteRecursively())
    check(stage.mkdirs())
    try {
        ZipInputStream(input.buffered()).use { zip ->
            val block = ByteArray(65536)
            while (true) {
                val entry = zip.nextEntry ?: break
                require(entry.name.startsWith("$MODEL_DIR/"))
                if (entry.isDirectory) continue
                val file = File(stage, entry.name.removePrefix("$MODEL_DIR/")).canonicalFile
                require(file.path.startsWith(stage.canonicalPath + File.separator))
                file.parentFile!!.mkdirs()
                file.outputStream().use { out ->
                    while (true) {
                        checkActive()
                        val n = zip.read(block)
                        if (n < 0) break
                        out.write(block, 0, n)
                    }
                }
            }
        }
        check(listOf("am/final.mdl", "conf/model.conf", "graph/HCLr.fst", "graph/Gr.fst")
            .all { File(stage, it).length() > 0 }) { "Incomplete offline model." }
        checkActive()
        check(stage.renameTo(target)) { "Unable to save the offline model." }
    } finally {
        if (stage.exists()) stage.deleteRecursively()
    }
}
