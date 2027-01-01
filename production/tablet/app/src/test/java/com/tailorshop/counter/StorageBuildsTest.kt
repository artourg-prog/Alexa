package com.tailorshop.counter

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** A made-up database: one function and a storage of signed links that run out. No real server, nothing published. */
class StorageBuildsTest {
    private val base = "https://db.example.invalid"
    private val apk: File = File(Files.createTempDirectory("builds").toFile(), "update.apk")
    private val pieces = listOf("one-".toByteArray(), "two-".toByteArray(), "three".toByteArray())
    private val whole = pieces.reduce { a, b -> a + b }
    private var version = 110L
    private var channel = "samsung"
    private var functionThere = true
    private var none = false
    private var approved: String? = "a".repeat(64)
    private var round = 0                       // links carry the round: a link of an older round has run out
    private var expireAfter = Int.MAX_VALUE     // GETs in a round before its links run out
    private var gets = 0
    private var missing = -1                    // a piece that never comes
    private var badPiece = -1
    private var wholeSha: String? = null
    private var linkHost = base
    private var changeAfterAsks = Int.MAX_VALUE // the newest build changes after this many asks
    private var asks = 0
    private val asked = mutableListOf<JSONObject>()

    private fun answer(): JSONObject {
        asks++; round++; gets = 0
        if (asks > changeAfterAsks) version = 111
        if (none) return JSONObject().put("ok", true).put("none", true).put("channel", channel)
        return JSONObject().put("ok", true).put("channel", channel).put("versionCode", version).put("versionName", "$version")
            .put("size", whole.size).put("sha256", wholeSha ?: StorageBuilds.sha256(whole))
            .put("parts", JSONArray(listOf("p0", "p1", "p2")))
            .put("partSha256", JSONArray(pieces.mapIndexed { i, b -> if (i == badPiece) "0".repeat(64) else StorageBuilds.sha256(b) }))
            .put("links", JSONArray((0..2).map { "$linkHost/storage/v1/object/sign/sofia/$version/p$it?round=$round" }))
            .put("expires_in", 300)
    }

    private val http: (String, JSONObject?) -> Pair<Int, ByteArray> = { url, body ->
        if (body != null) {
            assertEquals("$base/functions/v1/app-builds", url)
            asked += body
            if (!functionThere) 404 to ByteArray(0) else 200 to answer().toString().toByteArray()
        } else {
            val piece = Regex("/p(\\d)\\?round=(\\d+)").find(url)!!.groupValues
            val i = piece[1].toInt(); val r = piece[2].toInt()
            gets++
            when {
                r != round || gets > expireAfter -> 403 to ByteArray(0)
                i == missing -> 404 to ByteArray(0)
                else -> 200 to pieces[i]
            }
        }
    }

    private fun builds() = StorageBuilds(base, "samsung", { approved }, http)

    @Test fun aNewerBuildIsFetchedWholeAndChecked() {
        val b = builds()
        val m = b.download(109, apk)
        assertNotNull(b.lastReason, m)
        assertArrayEquals(whole, apk.readBytes())
        assertEquals(110L, m!!.getLong("versionCode"))
        val ask = asked.single()
        assertEquals("sofia", ask.getString("app")); assertEquals("samsung", ask.getString("channel")); assertEquals(109L, ask.getLong("installed"))
    }

    @Test fun anExpiredLinkIsAskedForAgainAndTheDownloadGoesOnAtThatPiece() {
        expireAfter = 1                                     // each round's links run out after one piece
        val m = builds().download(109, apk)
        assertNotNull(m)
        assertArrayEquals(whole, apk.readBytes())          // no piece twice, none missing
        assertEquals(3, asked.size)
    }

    @Test fun aPieceThatNeverComesMeansDrive() {
        missing = 1
        val b = builds()
        assertNull(b.download(109, apk))
        assertTrue(b.lastReason, b.lastReason.contains("piece 2"))
        assertFalse(apk.exists())
    }

    @Test fun aWrongShaMeansDrive() {
        badPiece = 2
        assertNull(builds().download(109, apk)); assertFalse(apk.exists())
        badPiece = -1; wholeSha = "f".repeat(64)
        val b = builds()
        assertNull(b.download(109, apk))
        assertEquals("file damaged", b.lastReason); assertFalse(apk.exists())
    }

    @Test fun aNewerBuildHalfwayIsNeverJoinedToTheOldOne() {
        expireAfter = 1; changeAfterAsks = 1
        val b = builds()
        assertNull(b.download(109, apk))
        assertTrue(b.lastReason, b.lastReason.contains("changed"))
        assertFalse(apk.exists())
    }

    @Test fun anotherChannelsBuildIsRefused() {
        channel = "boox"
        val b = builds()
        assertNull(b.download(109, apk))
        assertTrue(b.lastReason.contains("boox"))
        assertEquals(0, gets)
    }

    @Test fun noFunctionNothingPublishedNotNewerOrNotApprovedMeansDrive() {
        functionThere = false
        assertNull(builds().offer(109))
        functionThere = true; none = true
        assertNull(builds().offer(109))
        none = false
        assertNull(builds().offer(110))                     // the same build is not newer
        approved = null
        val b = builds()
        assertNull(b.offer(109)); assertEquals("device not approved", b.lastReason)
    }

    @Test fun aLinkOutsideTheDatabasesStorageIsRefused() {
        linkHost = "https://elsewhere.example.invalid"
        assertNull(builds().download(109, apk))
        assertEquals(0, gets)
    }

    @Test fun noAnswerMeansDrive() {
        val b = StorageBuilds(base, "samsung", { approved }) { _, _ -> throw java.net.SocketTimeoutException() }
        assertNull(b.offer(109))
        assertTrue(b.lastReason.startsWith("no answer"))
    }
    /** Settings says "Up to date" only after an answer. */
    @Test fun nothingNewerIsNotTheSameAsNoAnswer() {
        val b = builds(); assertNull(b.offer(110)); assertTrue(b.nothingNewer)
        assertNotNull(b.offer(109)); assertFalse(b.nothingNewer)
        approved = null; assertNull(b.offer(110)); assertFalse(b.nothingNewer)
    }
}
