package dev.armbat

import android.app.Activity
import android.content.res.AssetManager
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import java.io.File
import java.io.FileOutputStream

/**
 * The only thing this application shows: Minecraft 1.2.8.
 *
 * There is no library here and no shell. The archive ships inside the APK, is
 * unpacked once into the application's own storage and handed to the container's
 * standalone host, which is exactly the activity that runs an archive when the
 * launcher would have opened one: it asks for the shared storage and for the
 * permissions the archive declares, draws the boot screen, owns the guest's
 * window and ends the task when the game does.
 *
 * This activity is then finished, so the game's task has nothing of the container
 * behind it: leaving the game leaves the application.
 */
class MainActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(bootScreen())
        // The guest's task is restarted on its own after a process death; this
        // activity only exists to unpack and hand over once per process.
        if (savedInstanceState != null) {
            finish()
            return
        }
        Thread({
            val archive = try {
                unpackArchive()
            } catch (error: Throwable) {
                ArmbatLog.e(TAG, "archive unpack failed", error)
                runOnUiThread { showError(error.toString()) }
                return@Thread
            }
            runOnUiThread { handOver(archive) }
        }, "mc128-unpack").start()
    }

    /** A black window with one line, which the game's own window replaces. */
    private fun bootScreen(): FrameLayout {
        val screen = FrameLayout(this)
        screen.setBackgroundColor(LenixUi.backdrop)
        val text = TextView(this).apply {
            setTextColor(LenixUi.textPrimary)
            textSize = 16f
            gravity = Gravity.CENTER
            text = "Iniciando Minecraft…"
        }
        screen.addView(
            text,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )
        return screen
    }

    /**
     * Hands the archive to the host and leaves. The host runs it in a process of
     * its own, so this activity is of no use once the game owns the screen.
     */
    private fun handOver(archive: File) {
        if (isDestroyed || isFinishing) {
            return
        }
        // O nome e o ícone são do archive, não do container: é o que o recents,
        // a troca de apps e a notificação mostram (ver GuestActivity).
        Thread({
            val info = runCatching { Library(applicationContext).describe(archive.absolutePath) }
                .getOrNull()
            runOnUiThread {
                if (isDestroyed || isFinishing) {
                    return@runOnUiThread
                }
                GuestActivity.start(
                    this,
                    archive.absolutePath,
                    info?.label ?: LABEL,
                    info?.iconPath,
                )
                finish()
            }
        }, "armbat-identity").start()
    }

    private fun showError(message: String) {
        val text = TextView(this).apply {
            setBackgroundColor(LenixUi.backdrop)
            setTextColor(LenixUi.gold)
            textSize = 14f
            gravity = Gravity.CENTER
            text = "$message\n\nToque para fechar"
            setOnClickListener { finish() }
        }
        setContentView(text)
    }

    /**
     * The archive's file inside this application.
     *
     * The container reads the archive as a file, and the guest reads its assets
     * and its dex through the same path, so the APK that ships in the assets is
     * copied out once and reused. The length of the packaged entry decides
     * whether the copy is still the one this build carries.
     */
    private fun unpackArchive(): File {
        val target = File(filesDir, ARCHIVE)
        assets.openFd(ASSET).use { entry ->
            if (target.isFile && target.length() == entry.length) {
                return target
            }
            assets.open(ASSET, AssetManager.ACCESS_STREAMING).use { input ->
                FileOutputStream(target).use { output -> input.copyTo(output, 1 shl 20) }
            }
        }
        ArmbatLog.i(TAG, "archive unpacked: ${target.length()} bytes")
        return target
    }

    companion object {
        /** What the notification's close button asks a running guest host to do. */
        const val ACTION_CLOSE = "dev.armbat.CLOSE"

        /** An outside start that names an archive, as a pinned shortcut sends. */
        const val EXTRA_LAUNCH = "launch"

        const val TAG = "Mc128"

        /** The archive this application exists for, as it ships in the APK. */
        const val ASSET = "minecraft.apk"

        /** The name the container knows the unpacked archive by. */
        const val ARCHIVE = "minecraft-1.2.8.0.apk"

        /** What the game's task is called in recents. */
        const val LABEL = "Minecraft"
    }
}
