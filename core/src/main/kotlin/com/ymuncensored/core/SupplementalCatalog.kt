package com.ymuncensored.core

/**
 * Embedded supplemental index (33 verified entries from extension/supplemental.js, v0.4.7).
 * Main catalogs always take precedence on duplicate track IDs.
 */
object SupplementalCatalog {
    val ENTRIES: List<SupplementalEntry> = listOf(
        SupplementalEntry("artikl95-source/FckCensorData", "107367770", "Смокиш", "Lida, Слава КПСС"),
        SupplementalEntry("artikl95-source/FckCensorData", "111948550", "Кики", "Экспайн"),
        SupplementalEntry("artikl95-source/FckCensorData", "118851341", "Толер (До предела)", "лучнадежды"),
        SupplementalEntry("artikl95-source/FckCensorData", "121004904", "Новогодняя", "BOOKER"),
        SupplementalEntry("artikl95-source/FckCensorData", "25785332", "Дисконнект", "Loc-Dog"),
        SupplementalEntry("artikl95-source/FckCensorData", "25785337", "Присел и пиздец", "Loc-Dog"),
        SupplementalEntry("artikl95-source/FckCensorData", "25785339", "Подгрузило", "Loc-Dog"),
        SupplementalEntry("artikl95-source/FckCensorData", "51039987", "Я сошёл с ума", "1.Kla$"),
        SupplementalEntry("artikl95-source/FckCensorData", "51040068", "Я хочу", "1.Kla$, CZAR"),
        SupplementalEntry("artikl95-source/FckCensorData", "72521790", "Любит небо", "Loc-Dog х Koala х the First Station"),
        SupplementalEntry("artikl95-source/FckCensorData", "94960284", "Есть че вспомнить", "Loc-Dog, GUF"),
        SupplementalEntry("d1343243423234/FckCensorData", "132521805"),
        SupplementalEntry("kotzillac/FckCensorData", "144998587", "СВЕТЛАНА!", "NEXTIME"),
        SupplementalEntry("kotzillac/FckCensorData", "145242788", "ALASKA PUFFER 2", "паранойя"),
        SupplementalEntry("kotzillac/FckCensorData", "146150936", "АНТИСВЕТЛАНА", "NEXTIME"),
        SupplementalEntry("S4YN3X/FkCensorData", "111001123", "Невменоз", "две тысячи ярдов"),
        SupplementalEntry("S4YN3X/FkCensorData", "113268472", "стимуляторы", "две тысячи ярдов"),
        SupplementalEntry("S4YN3X/FkCensorData", "145467517", "Uno dos tres", "KURT GUETTO, TRAKOV"),
        SupplementalEntry("S4YN3X/FkCensorData", "41152828", "Витамин", "RASA, kavabanga Depo kolibri"),
        SupplementalEntry("S4YN3X/FkCensorData", "50534118", "С особым настроением", "УННВ"),
        SupplementalEntry("S4YN3X/FkCensorData", "67304889", "Ананасовый сироп", "Natan, Ганвест"),
        SupplementalEntry("seuyh/FckCensorDataAdditional", "105628871"),
        SupplementalEntry("seuyh/FckCensorDataAdditional", "106476833"),
        SupplementalEntry("seuyh/FckCensorDataAdditional", "106844308"),
        SupplementalEntry("seuyh/FckCensorDataAdditional", "107482028"),
        SupplementalEntry("seuyh/FckCensorDataAdditional", "107827233"),
        SupplementalEntry("seuyh/FckCensorDataAdditional", "112873872"),
        SupplementalEntry("seuyh/FckCensorDataAdditional", "124085087"),
        SupplementalEntry("seuyh/FckCensorDataAdditional", "131240179"),
        SupplementalEntry("seuyh/FckCensorDataAdditional", "137656533"),
        SupplementalEntry("seuyh/FckCensorDataAdditional", "77226183"),
        SupplementalEntry("seuyh/FckCensorDataAdditional", "99697486"),
        SupplementalEntry("seuyh/FckCensorDataAdditional", "99697494"),
    )

    fun toMap(): Map<String, TrackRecord> {
        val out = LinkedHashMap<String, TrackRecord>(ENTRIES.size)
        for (entry in ENTRIES.take(CatalogAllowlist.MAX_CATALOG_ENTRIES)) {
            val key = CatalogAllowlist.normalizeId(entry.id)
            if (key.isEmpty() || !CatalogAllowlist.isValidRepoSlug(entry.repo) || out.containsKey(key)) continue
            val url = "https://raw.githubusercontent.com/${entry.repo}/refs/heads/main/tracks/$key"
            val allowed = CatalogAllowlist.allowedUrl(url) ?: continue
            if (!CatalogAllowlist.isAllowedAudioUrl(allowed)) continue
            out[key] = TrackRecord(
                id = key,
                url = allowed,
                title = CatalogAllowlist.cleanText(entry.title),
                artists = CatalogAllowlist.cleanText(entry.artists),
                durationMs = 0L,
            )
        }
        return out
    }
}
