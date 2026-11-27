package com.laguku.player.metadata

/**
 * Non-destructive display formatter that cleans track titles and artist names
 * for UI presentation without mutating underlying audio tags or files.
 */
object SongDisplayFormatter {

    private val EXTENSION_REGEX = Regex("""\.(mp3|flac|wav|m4a|ogg|opus|aac|alac|wma)$""", RegexOption.IGNORE_CASE)
    private val LEADING_TRACK_NUM_REGEX = Regex("""^\d{1,3}\s*(?:[.\-_)]|\s+-\s+)\s*""")
    private val VIDEO_NOISE_REGEX = Regex(
        """[\(\[]\s*(?:official\s*(?:music\s*)?(?:video|audio|lyric\s*video|lyrics?|visualizer|mv)|lyric\s*visualizer|lyric\s*video|paroles\s*/\s*lyrics|lyrics\s*/\s*paroles|paroles|lyrics?|visualizer|official|audio|mv|hd|4k)\s*[\)\]]""",
        RegexOption.IGNORE_CASE
    )
    private val TOPIC_SUFFIX_REGEX = Regex("""\s*-\s*topic$""", RegexOption.IGNORE_CASE)
    private val MULTI_SPACE_REGEX = Regex("""\s{2,}""")

    private val UNKNOWN_ARTISTS = setOf(
        "", "<unknown>", "unknown", "unknown artist", "artis tidak diketahui"
    )

    fun formatTitle(
        rawTitle: String,
        rawArtist: String = "",
        fallback: String = "Judul Tidak Diketahui"
    ): String {
        val trimmedRaw = rawTitle.trim()
        if (trimmedRaw.isEmpty()) return fallback

        var cleaned = EXTENSION_REGEX.replace(trimmedRaw, "")
        cleaned = LEADING_TRACK_NUM_REGEX.replace(cleaned, "")
        cleaned = VIDEO_NOISE_REGEX.replace(cleaned, " ")
        cleaned = MULTI_SPACE_REGEX.replace(cleaned, " ").trim()

        val cleanArtist = formatArtist(rawArtist, fallback = "")
        if (cleanArtist.isNotEmpty()) {
            cleaned = stripDuplicatedArtist(cleaned, cleanArtist)
        }

        cleaned = cleaned.trim(' ', '-', '\u2013', '\u2014', '|')
        cleaned = MULTI_SPACE_REGEX.replace(cleaned, " ").trim()
        return cleaned.ifEmpty { trimmedRaw }
    }

    fun formatArtist(
        rawArtist: String,
        fallback: String = "Artis Tidak Diketahui"
    ): String {
        val trimmed = rawArtist.trim()
        if (trimmed.lowercase() in UNKNOWN_ARTISTS) return fallback
        val stripped = TOPIC_SUFFIX_REGEX.replace(trimmed, "").trim()
        return if (stripped.lowercase() in UNKNOWN_ARTISTS) fallback else stripped
    }

    private fun stripDuplicatedArtist(title: String, artist: String): String {
        val escaped = Regex.escape(artist)
        val prefixRegex = Regex("""^$escaped\s*[-–—|]\s*""", RegexOption.IGNORE_CASE)
        val afterPrefix = prefixRegex.replaceFirst(title, "").trim()
        if (afterPrefix.isNotEmpty() && afterPrefix != title) {
            return afterPrefix
        }
        val suffixRegex = Regex("""\s*[-–—|]\s*$escaped$""", RegexOption.IGNORE_CASE)
        val afterSuffix = suffixRegex.replaceFirst(title, "").trim()
        if (afterSuffix.isNotEmpty() && afterSuffix != title) {
            return afterSuffix
        }
        return title
    }
}
