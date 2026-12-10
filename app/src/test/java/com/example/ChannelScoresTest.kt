package com.example

import com.example.governor.ChannelScores
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChannelScoresTest {
    private val line = "#cgscore | Score: 78 | Conf: High | Device: Infinix X6833B | SoC: MT6789 | " +
        "CPU: 2200 MHz | GPU: 1775 MHz | RAM: 8 GB | Android: 15 | ROM: AxionOS | Perf: 70 | Eff: 65 | Hours: 12.3 | App: 5.4.6"

    private val info = ChannelScores.DeviceInfo(
        device = "Infinix X6833B", soc = "MT6789", cpuMhz = 2200, gpuMhz = 1775,
        ramGb = 8, android = "15", rom = "AxionOS"
    )

    @Test fun parsesLine() {
        val e = ChannelScores.parseLine(line)!!
        assertEquals(78, e.score)
        assertEquals("Infinix X6833B", e.device)
        assertEquals(1775, e.gpuMhz)
        assertEquals(8, e.ramGb)
        assertEquals(70, e.parts["Performance"])
        assertEquals(12.3f, e.hours!!, 0.01f)
    }

    @Test fun parsesDeviceId() {
        val e = ChannelScores.parseLine("#cgscore | Score: 50 | DevID: AbC1234567")!!
        assertEquals("abc1234567", e.devId)
        assertEquals("id:abc1234567", e.identityKey)
    }

    @Test fun rejectsBadScore() {
        assertNull(ChannelScores.parseLine("#cgscore | Score: 150"))
        assertNull(ChannelScores.parseLine("hello | Score: 50"))
    }

    @Test fun submitOpensTheScoreChannelDirectly() {
        assertEquals("https://t.me/coregovernorscores", ChannelScores.submitUrl())
        assertEquals(ChannelScores.CHANNEL_URL, ChannelScores.submitUrl())
    }

    @Test fun parsesPreviewHtml() {
        val html = """
            <div class="tgme_widget_message" data-post="coregovernorscores/5">
              <div class="tgme_widget_message_text js-message_text" dir="auto"><a href="?q=%23cgscore">#cgscore</a> | Score: 60 | Device: Old | SoC: MT6789 | ROM: X</div>
            </div>
            <div class="tgme_widget_message" data-post="coregovernorscores/9">
              <div class="tgme_widget_message_text js-message_text" dir="auto"><a href="?q=%23cgscore">#cgscore</a> | Score: 81 | Device: Old | SoC: MT6789 | ROM: X<br/>| RAM: 8 GB</div>
            </div>
            <div class="tgme_widget_message" data-post="coregovernorscores/10">
              <div class="tgme_widget_message_text js-message_text" dir="auto">Welcome &amp; rules</div>
            </div>
        """.trimIndent()
        val entries = ChannelScores.entriesFrom(ChannelScores.parsePage(html))
        assertEquals(1, entries.size)           // same setup: newest post (id 9) wins
        assertEquals(81, entries[0].score)
        assertEquals(8, entries[0].ramGb)       // wrapped line joined back
    }

    @Test fun compareRanks() {
        val es = listOf(90, 70, 50).map { ChannelScores.parseLine("#cgscore | Score: $it | SoC: MT6789")!! }
        val c = ChannelScores.compare(75, es, info)!!
        assertEquals(2, c.rank)
        assertEquals(4, c.total)
        assertEquals(70, c.sameSocAvg)
    }

    @Test fun myListedScoreIsNotCountedTwice() {
        val mine = "#cgscore | Score: 44 | Device: TECNO KM6 | SoC: MT6789 | ROM: BP4A | DevID: abc1234567"
        val other = "#cgscore | Score: 60 | Device: Other | SoC: MT6789 | ROM: X | DevID: 0011223344"
        val entries = ChannelScores.entriesFrom(listOf(1L to mine, 2L to other))
        val myInfo = info.copy(device = "TECNO KM6", rom = "BP4A")
        val c = ChannelScores.compare(44, entries, myInfo, "abc1234567")!!
        assertEquals(2, c.rank)
        assertEquals(2, c.total)   // my device is already one of the two entries
    }

    @Test fun oldPostWithoutIdStillMatchesByDeviceAndRom() {
        val mine = "#cgscore | Score: 44 | Device: TECNO KM6 | SoC: MT6789 | ROM: BP4A"
        val entries = ChannelScores.entriesFrom(listOf(1L to mine))
        val myInfo = info.copy(device = "TECNO KM6", rom = "BP4A")
        val c = ChannelScores.compare(44, entries, myInfo)!!
        assertEquals(1, c.total)
    }

    @Test fun reuploadFromTheSameDeviceReplacesTheOldScore() {
        val a = "#cgscore | Score: 40 | Device: TECNO KM6 | SoC: MT6789 | ROM: Old | DevID: abc1234567"
        val b = "#cgscore | Score: 70 | Device: TECNO KM6 | SoC: MT6789 | ROM: New | DevID: abc1234567"
        val entries = ChannelScores.entriesFrom(listOf(1L to a, 2L to b))
        assertEquals(1, entries.size)
        assertEquals(70, entries[0].score)
    }

    @Test fun legacyDuplicatesOfOneDeviceMerge() {
        // Old posts have no DevID and differed only in the capped CPU line: still one device.
        val a = "#cgscore | Score: 40 | Device: TECNO KM6 | SoC: MT6789 | CPU: 2000 MHz | ROM: BP4A"
        val b = "#cgscore | Score: 44 | Device: TECNO KM6 | SoC: MT6789 | CPU: 2200 MHz | ROM: BP4A"
        val entries = ChannelScores.entriesFrom(listOf(1L to a, 2L to b))
        assertEquals(1, entries.size)
        assertEquals(44, entries[0].score)
    }

    @Test fun uploadTimelineKeepsEveryPostOfThisDevice() {
        val posts = listOf(
            1L to "#cgscore | Score: 40 | Device: TECNO KM6 | SoC: MT6789 | ROM: BP4A | DevID: abc1234567",
            2L to "#cgscore | Score: 55 | Device: Other | SoC: MT6789 | ROM: X | DevID: 0011223344",
            3L to "#cgscore | Score: 51 | Device: TECNO KM6 | SoC: MT6789 | ROM: BP4A | DevID: abc1234567"
        )
        val all = ChannelScores.allEntriesFrom(posts)
        assertEquals(3, all.size)
        val myInfo = info.copy(device = "TECNO KM6", rom = "BP4A")
        // Newest first: the first one is the score that is listed.
        assertEquals(listOf(51, 40), ChannelScores.myUploads(all, myInfo, "abc1234567").map { it.score })
        // The ranking still lists one entry per device.
        assertEquals(2, ChannelScores.entriesFrom(posts).size)
    }

    @Test fun deviceIdIsStableShortAndOpaque() {
        val id = ChannelScores.deviceIdFrom("seed|x|y")
        assertEquals(id, ChannelScores.deviceIdFrom("seed|x|y"))
        assertEquals(10, id.length)
        assertTrue(id.matches(Regex("[0-9a-f]{10}")))
        assertNotEquals(id, ChannelScores.deviceIdFrom("seed|x|z"))
        // The raw seed never appears in the published id.
        assertTrue(!id.contains("seed"))
    }
}
