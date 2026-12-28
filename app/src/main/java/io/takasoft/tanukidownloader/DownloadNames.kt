package io.takasoft.tanukidownloader

internal object DownloadNames {
    private val forbidden = Regex("""[<>:"/\\|?*\p{Cntrl}]""")

    fun folderError(subfolder: String): String? {
        if (subfolder.isBlank()) return null
        if (subfolder.toByteArray().size > 200 ||
            subfolder.split('/').any { partError(it) != null }) {
            return "Use visible folder names separated by /, for example Albums/Live."
        }
        return null
    }

    fun titleError(title: String): String? = partError(title.trim())

    private fun partError(value: String): String? = when {
        value.isBlank() -> "Enter a name."
        value != value.trim() || value.startsWith('.') || value.endsWith('.') || forbidden.containsMatchIn(value) ->
            "Use a visible name without slashes or other reserved characters."
        value.toByteArray().size > 120 -> "Use a shorter name."
        else -> null
    }

    fun renamedFile(original: String, title: String): String {
        require(titleError(title) == null)
        val id = OutputFiles.videoIdFromName(original)
        val extension = original.substringAfterLast('.', "")
        return title.trim() + (id?.let { " [$it]" } ?: "") + (if (extension.isEmpty()) "" else ".$extension")
    }

    /**
     * Makes [title] usable as a saved title: reserved characters become spaces, leading dots and outer
     * spaces go, and it is cut by whole characters so it fits 120 bytes together with [suffix], which
     * is always kept. An empty result uses [fallback]. Without a suffix, trailing dots are dropped too,
     * because a saved name can't end with one. The result passes [titleError].
     */
    fun safeTitle(title: String, suffix: String = "", fallback: String): String {
        val cleaned = title.replace(forbidden, " ").trim().trimStart('.').trimEnd().ifEmpty { fallback }
        val base = buildString {
            for (point in cleaned.codePoints().toArray()) {
                val next = String(Character.toChars(point))
                if ((this.toString() + next + suffix).toByteArray().size > 120) break
                append(next)
            }
        }.trimEnd().let { if (suffix.isEmpty()) it.trimEnd('.').trimEnd() else it }
        return base.ifEmpty { fallback } + suffix
    }
}
