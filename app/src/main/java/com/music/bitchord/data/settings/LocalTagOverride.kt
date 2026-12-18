package com.music.bitchord.data.settings

/**
 * Tag values kept only inside the app for a local file whose bytes could not
 * be rewritten — a format the tag writer does not support, or a file Android
 * would not let the app write. Applied over the scanned MediaStore row by
 * LocalMediaRepository so the edit still shows in the library; the file
 * itself keeps its original tags. (Shape from ReChord's LocalTagOverride,
 * minus its artwork fields — Discguise has no artwork overrides.)
 */
data class LocalTagOverride(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val albumArtist: String = "",
    val trackNumber: Int? = null,
    val discNumber: Int? = null,
    val genre: String = "",
    val year: String = "",
)
