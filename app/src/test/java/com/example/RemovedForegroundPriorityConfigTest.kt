package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.ConfigStorage
import com.example.data.PresetItem
import com.example.model.HardwareSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RemovedForegroundPriorityConfigTest {
    private val oldKeysJson = """
        "fgPriorityEnabled": true,
        "fgPriorityNice": -15,
        "fgHogNice": 19,
    """.trimIndent()

    @Test
    fun oldConfigWithRemovedPriorityKeysLoadsAndTheyAreDroppedOnSave() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val f = File(ctx.filesDir, "core_governor_config.json")
        try {
            f.writeText(
                """{
                    $oldKeysJson
                    "hwcPriorityEnabled": true,
                    "hwcPriorityNice": -12,
                    "bgUserDemoteEnabled": true,
                    "bgUserDemoteNice": 12
                }"""
            )
            val storage = ConfigStorage(ctx)
            val loaded = storage.loadConfig()
            assertTrue(loaded.hwcPriorityEnabled)
            assertEquals(-12, loaded.hwcPriorityNice)
            assertTrue(loaded.bgUserDemoteEnabled)
            assertEquals(12, loaded.bgUserDemoteNice)

            storage.saveConfig(loaded)
            val saved = f.readText()
            assertFalse(saved.contains("fgPriorityEnabled"))
            assertFalse(saved.contains("fgPriorityNice"))
            assertFalse(saved.contains("fgHogNice"))
            assertTrue(saved.contains("\"hwcPriorityEnabled\":true"))
            assertTrue(saved.contains("\"bgUserDemoteEnabled\":true"))
        } finally {
            f.delete()
        }
    }

    @Test
    fun oldPresetWithRemovedPriorityKeysLoadsAndTheyAreDroppedOnSave() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val f = File(ctx.filesDir, "core_governor_presets.json")
        try {
            f.writeText(
                """[{
                    "id": "user_old",
                    "name": "Old preset",
                    "builtIn": false,
                    "config": {
                        $oldKeysJson
                        "hwcPriorityEnabled": true,
                        "hwcPriorityNice": -11,
                        "bgUserDemoteEnabled": true,
                        "bgUserDemoteNice": 9
                    }
                }]"""
            )
            val storage = ConfigStorage(ctx)
            val presets = storage.loadPresets(HardwareSpec())
            val user = presets.firstOrNull { it.id == "user_old" }
            assertNotNull(user)
            assertTrue(user!!.config.hwcPriorityEnabled)
            assertEquals(-11, user.config.hwcPriorityNice)
            assertTrue(user.config.bgUserDemoteEnabled)
            assertEquals(9, user.config.bgUserDemoteNice)

            storage.saveUserPresets(listOf(PresetItem("user_old", "Old preset", false, user.config)))
            val saved = f.readText()
            assertFalse(saved.contains("fgPriorityEnabled"))
            assertFalse(saved.contains("fgPriorityNice"))
            assertFalse(saved.contains("fgHogNice"))
            assertTrue(saved.contains("\"hwcPriorityEnabled\":true"))
            assertTrue(saved.contains("\"bgUserDemoteEnabled\":true"))
        } finally {
            f.delete()
        }
    }
}
