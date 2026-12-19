package tv.own.owntv.player

internal object FilmFormat {
    fun video(description: String?): String? {
        val text = description?.lowercase() ?: return null
        return when {
            listOf("dvhe", "dvh1", "dva1", "dvav", "dolby-vision", "dolby vision").any { it in text } -> "Dolby Vision"
            "hdr10+" in text || "hdr10plus" in text -> "HDR10+"
            else -> null
        }
    }

    fun audio(description: String?): String? {
        val text = description?.lowercase() ?: return null
        return when {
            "joc" in text || "atmos" in text -> "Dolby Atmos"
            "truehd" in text || "true-hd" in text -> "Dolby TrueHD"
            "eac3" in text || "ec-3" in text -> "Dolby Digital Plus"
            "ac3" in text || "ac-3" in text -> "Dolby Digital"
            "dts-hd" in text || "dtshd" in text -> "DTS-HD"
            "dts" in text -> "DTS"
            "aac" in text || "mp4a" in text -> "AAC"
            else -> null
        }
    }
}
