package com.ymuncensored.core

data class TrackRecord(
    val id: String,
    val url: String,
    val title: String = "",
    val artists: String = "",
    val durationMs: Long = 0L,
    val synthetic: Boolean = CatalogAllowlist.isSyntheticId(id),
)

data class TrackNameMeta(
    val title: String,
    val artists: String,
)

data class SupplementalEntry(
    val repo: String,
    val id: String,
    val title: String = "",
    val artists: String = "",
)

data class CatalogSnapshot(
    val entries: Map<String, TrackRecord>,
    val updatedAtMs: Long,
    val error: String = "",
    val partial: Boolean = false,
) {
    val totalCount: Int get() = entries.size
    val namedCount: Int get() = entries.values.count { it.title.isNotEmpty() }
    val restoredCount: Int get() = entries.values.count { it.synthetic }

    fun nativeTrackUrl(rawTrackId: String?): String? {
        val id = CatalogAllowlist.normalizeId(rawTrackId)
        if (id.isEmpty() || CatalogAllowlist.isSyntheticId(id)) return null
        return entries[id]?.url
    }

    fun anyTrackUrl(rawTrackId: String?): String? {
        val id = CatalogAllowlist.normalizeId(rawTrackId)
        if (id.isEmpty()) return null
        return entries[id]?.url
    }
}

sealed class AudioFetchResult {
    data class Success(val filePath: String, val sizeBytes: Long) : AudioFetchResult()
    data class Failure(val reason: String) : AudioFetchResult()
}
