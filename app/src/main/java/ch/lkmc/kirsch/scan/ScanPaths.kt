package ch.lkmc.kirsch.scan

import java.io.File

/** Resolves manifest asset paths without letting them leave their scan directory. */
internal object ScanPaths {
    fun resolve(root: File, relativePath: String, label: String = "Scan asset"): File {
        require(relativePath.isNotBlank() && !relativePath.startsWith("/") && !relativePath.contains('\\')) {
            "$label path is invalid"
        }
        require(relativePath.split('/').none { it.isEmpty() || it == "." || it == ".." }) {
            "$label path is invalid"
        }
        val canonicalRoot = root.canonicalFile
        val resolved = File(canonicalRoot, relativePath).canonicalFile
        require(resolved.toPath().startsWith(canonicalRoot.toPath()) && resolved != canonicalRoot) {
            "$label is outside scan storage"
        }
        return resolved
    }
}
