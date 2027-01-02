package com.example.governor

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

sealed class InstallStep {
    object None : InstallStep()
    data class Downloading(val pct: Int) : InstallStep()
    data class Ready(val apk: File, val url: String) : InstallStep()
    object Installing : InstallStep()
    data class Error(val reason: String) : InstallStep()
}

/** Downloads a release APK, installs it over this app with root and opens the app again. */
object SelfUpdater {
    val step = MutableStateFlow<InstallStep>(InstallStep.None)
    private const val STAGED = "/data/local/tmp/coregovernor-update.apk"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun download(ctx: Context, url: String) {
        if (step.value is InstallStep.Downloading || step.value is InstallStep.Installing) return
        step.value = InstallStep.Downloading(0)
        val app = ctx.applicationContext
        scope.launch {
            try {
                val file = File(app.cacheDir, "update.apk")
                val c = URL(url).openConnection() as HttpURLConnection
                c.connectTimeout = 15_000
                c.readTimeout = 30_000
                try {
                    check(c.responseCode == 200) { "HTTP ${c.responseCode}" }
                    val total = c.contentLength.toLong()
                    var done = 0L
                    c.inputStream.use { input ->
                        file.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                done += n
                                if (total > 0) step.value = InstallStep.Downloading((done * 100 / total).toInt())
                            }
                        }
                    }
                    check(total <= 0 || done == total) { "Download incomplete" }
                } finally {
                    c.disconnect()
                }
                val info = app.packageManager.getPackageArchiveInfo(file.path, 0)
                check(info?.packageName == app.packageName) { "Not a CoreGovernor APK" }
                step.value = InstallStep.Ready(file, url)
            } catch (e: Exception) {
                step.value = InstallStep.Error(e.message ?: "Download failed")
            }
        }
    }

    fun install(ctx: Context, engine: GovernorEngine, apk: File) {
        step.value = InstallStep.Installing
        val pkg = ctx.packageName
        scope.launch {
            try {
                val copied = engine.rootShell.exec("cp '${apk.path}' $STAGED && chmod 644 $STAGED")
                check(copied.exitCode == 0) { "Root is needed to install" }
                // Give the clocks back before the app is replaced.
                engine.stopAndRestore()
                // setsid keeps this alive while Android kills the old app.
                engine.rootShell.exec(
                    "setsid sh -c 'pm install -r $STAGED > $STAGED.log 2>&1; rm -f $STAGED; " +
                        "am start -n $pkg/com.example.MainActivity' >/dev/null 2>&1 &"
                )
                delay(60_000L)
                // Still running, so the install did not replace us.
                step.value = InstallStep.Error(engine.rootShell.readFile("$STAGED.log")?.trim().orEmpty().ifBlank { "Install failed" })
            } catch (e: Exception) {
                step.value = InstallStep.Error(e.message ?: "Install failed")
            }
        }
    }
}
