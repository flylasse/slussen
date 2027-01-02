package slussen.app.platform.clipboard

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle

/** The device's clipboard (UC-015 step 2), which takes a text only when the Operator chooses to copy it. */
class DeviceClipboard(private val context: Context) {
    // UC-015 BR-004: Slussen copies the balances only when the Operator chooses it, and sends the text nowhere itself.
    /** Places [text] on the clipboard, marked sensitive so that Android shows no preview of it; false when the device does not take it (A4). */
    fun copy(text: String): Boolean = try {
        val clip = ClipData.newPlainText("Slussen balances", text)
        // The key of ClipDescription.EXTRA_IS_SENSITIVE, which Android 13 and later read and earlier versions ignore.
        clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        true
    } catch (refused: RuntimeException) {
        false
    }
}
