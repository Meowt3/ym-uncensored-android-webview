package com.ymuncensored.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

class CoreUnitTests {
    @Test
    fun `allowlist validates upstream shards, supplemental, and custom repo`() {
        assertTrue(
            CatalogAllowlist.isAllowedAudioUrl(
                "https://raw.githubusercontent.com/fcensor-data/FkCensorData_99/refs/heads/main/tracks/123456",
            ),
        )
        assertTrue(
            CatalogAllowlist.isAllowedAudioUrl(
                "https://raw.githubusercontent.com/Meowt3/ym-uncensored-custom-db/refs/heads/main/tracks/999888",
            ),
        )
        assertFalse(
            CatalogAllowlist.isAllowedAudioUrl("https://evil.example.com/tracks/123456"),
        )
        assertFalse(
            CatalogAllowlist.isAllowedAudioUrl(
                "http://raw.githubusercontent.com/Hazzz895/FckCensorData/main/tracks/123456",
            ),
        )
    }

    @Test
    fun `mp3 header validation accepts ID3 and MPEG sync only`() {
        assertTrue(CatalogAllowlist.isValidMp3Header(byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte())))
        assertTrue(CatalogAllowlist.isValidMp3Header(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte())))
        assertFalse(CatalogAllowlist.isValidMp3Header(byteArrayOf('O'.code.toByte(), 'g'.code.toByte(), 'g'.code.toByte())))
        assertFalse(CatalogAllowlist.isValidMp3Header(byteArrayOf(0x00, 0x01)))
    }

    @Test
    fun `supplemental catalog has all 33 verified records`() {
        val map = SupplementalCatalog.toMap()
        assertEquals(33, map.size)
        assertEquals("Смокиш", map["107367770"]?.title)
    }

    @Test
    fun `custom catalog overrides upstream with highest priority`() {
        val legacy = CatalogParser.parseLegacyJson(
            """{"tracks":{"12345":"https://raw.githubusercontent.com/Hazzz895/FckCensorData/main/tracks/12345"}}""",
        )
        val custom = CatalogParser.parseCustomJson(
            """{"tracks":{"12345":{"title":"Мой трек","artists":"Артист","durationMs":180000}}}""",
        )
        val merged = CatalogParser.mergeCatalog(legacy = legacy, v2 = emptyMap(), custom = custom)
        val rec = merged["12345"]
        assertNotNull(rec)
        assertTrue(rec!!.url.contains("Meowt3/ym-uncensored-custom-db/refs/heads/main/tracks/12345"))
        assertEquals("Мой трек", rec.title)
        assertEquals(180_000L, rec.durationMs)
    }

    @Test
    fun `matcher handles yo-to-e, explicit tags, duration check, and synthetic exclusion`() {
        val records = listOf(
            TrackRecord(
                id = "51039987",
                url = "https://raw.githubusercontent.com/artikl95-source/FckCensorData/refs/heads/main/tracks/51039987",
                title = "Я сошёл с ума",
                artists = "1.Kla$",
                durationMs = 200_000L,
            ),
            TrackRecord(
                id = "600000012345678",
                url = "https://raw.githubusercontent.com/fcensor-data/FkCensorData_01/main/tracks/600000012345678",
                title = "Удалённый трек",
                artists = "Тест",
                durationMs = 150_000L,
            ),
        )
        val matcher = TrackMatcher(records)

        val hit = matcher.matchActiveTrack(
            mediaId = null,
            title = "Я сошел с ума (Explicit)",
            artist = "1.Kla$",
            durationMs = 201_500L,
        )
        assertEquals("51039987", hit?.id)

        // Mismatched duration (>6s off) rejects remix false positive
        val missRemix = matcher.matchActiveTrack(
            mediaId = null,
            title = "Я сошел с ума",
            artist = "1.Kla$",
            durationMs = 260_000L,
        )
        assertNull(missRemix)

        // Synthetic IDs never match active Yandex Music playback
        val missSynth = matcher.matchActiveTrack(
            mediaId = "600000012345678",
            title = "Удалённый трек",
            artist = "Тест",
        )
        assertNull(missSynth)
    }

    @Test
    fun `streaming audio proxy serves cached mp3 with 206 Range support`(@TempDir tempDir: File) {
        val mp3Bytes = ByteArray(1024) { i -> if (i == 0) 'I'.code.toByte() else if (i == 1) 'D'.code.toByte() else if (i == 2) '3'.code.toByte() else (i % 127).toByte() }
        File(tempDir, "107367770.mp3").writeBytes(mp3Bytes)

        val proxy = StreamingAudioProxy(cacheDir = tempDir, urlResolver = { null })
        val port = proxy.start()
        try {
            assertTrue(port > 0)
            val conn = URL("http://127.0.0.1:$port/track/107367770").openConnection() as HttpURLConnection
            conn.setRequestProperty("Range", "bytes=0-127")
            assertEquals(206, conn.responseCode)
            assertEquals("audio/mpeg", conn.contentType)
            assertEquals("bytes 0-127/1024", conn.getHeaderField("Content-Range"))
            val body = conn.inputStream.readBytes()
            assertEquals(128, body.size)
            assertEquals('I'.code.toByte(), body[0])
        } finally {
            proxy.stop()
        }
    }
}
