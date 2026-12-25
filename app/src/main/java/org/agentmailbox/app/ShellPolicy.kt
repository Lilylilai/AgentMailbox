package org.agentmailbox.app

internal object ShellPolicy {
    const val ORIGIN = "https://appassets.androidplatform.net"
    const val HOME = "$ORIGIN/index.html"
    private val files = setOf("app.js", "draft.js", "registry.js", "materials.js", "editor.js", "images.js",
        "admin.js","catalog.js","host.js","raster.js","style.css", "vendor/dist/index.min.js")

    // Match the entire serialized URL. Never turn an untrusted path into a file name.
    fun asset(url: String, main: Boolean, method: String): String? {
        if (method != "GET") return null
        if (main) return if (url == HOME) "index.html" else null
        val path = url.removePrefix("$ORIGIN/")
        if (url == "$ORIGIN/$path" && (
                path.matches(Regex("design/original-stickers-v0[.]1/print-v1/(manifest[.]json|rasters/(96|144|192)/[a-z-]+[.]png)")) ||
                path.matches(Regex("design/original-borders-v0[.]1/(manifest[.]json|thermal/[A-F]/[a-z_-]+[.]png)"))
            )) return path
        return files.firstOrNull { url == "$ORIGIN/$it" }
    }

    enum class Action { PICK, FONT, CUSTOM, DIAGNOSTICS, BLOCK }
    fun action(from: String?, url: String, main: Boolean, gesture: Boolean, method: String): Action {
        if (from != HOME || !main || !gesture || method != "GET") return Action.BLOCK
        return when (url) {
            "$ORIGIN/font" -> Action.FONT
            "$ORIGIN/custom" -> Action.CUSTOM
            "$ORIGIN/pick" -> Action.PICK
            "$ORIGIN/diagnostics" -> Action.DIAGNOSTICS
            else -> Action.BLOCK
        }
    }
}

// Owned by a single Activity. A re-created host must never consume a previous host's grant.
internal class Picker(var next: Int = 100) {
    private var pending = -1
    private var importing = false
    val busy get() = pending != -1 || importing

    fun begin(): Int? {
        if (busy) return null
        pending = next++
        if (next > 65534) next = 100
        return pending
    }

    fun result(code: Int, singleContent: Boolean): Boolean {
        if (code < 100 || code != pending) return false
        pending = -1
        importing = singleContent
        return singleContent
    }

    fun finish() { importing = false }
    fun dispose() { pending = -1; finish() }
}
