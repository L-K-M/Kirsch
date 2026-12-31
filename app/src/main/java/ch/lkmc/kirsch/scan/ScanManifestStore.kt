package ch.lkmc.kirsch.scan

import java.io.File
import org.json.JSONObject

object ScanManifestStore {
    private val lock = Any()

    fun read(file: File): JSONObject = locked { JSONObject(file.readText()) }

    fun write(file: File, value: JSONObject) = locked { writeLocked(file, value) }

    fun update(file: File, transform: (JSONObject) -> Unit): JSONObject = locked {
        val value = JSONObject(file.readText())
        transform(value)
        writeLocked(file, value)
        value
    }

    fun <T> locked(action: () -> T): T = synchronized(lock, action)

    private fun writeLocked(destination: File, value: JSONObject) {
        ScanFileWriter.writeBytes(destination, (value.toString(2) + "\n").toByteArray(Charsets.UTF_8))
    }
}
