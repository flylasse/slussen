package slussen.persistence

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File

/** The app's own files on the device or emulator, wiped before each instrumented test so every test starts fresh. */
object DeviceFiles {
    val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    fun wipe() {
        // ADR-002 §8 step 4 (S-B-110): a part one test stopped is not stopped for the next, as in a new process.
        StoppedParts.forgetForTests()
        val databases = SlussenDatabases.mainFile(context).parentFile
        listOfNotNull(databases, context.noBackupFilesDir).forEach { directory ->
            directory.listFiles()?.forEach { it.deleteRecursively() }
        }
    }

    /**
     * The First Upload Matching every new installation opens (UC-006 BR-017), confirmed as planted data, for a test of the
     * rules that hold only while none is open (UC-003 BR-006).
     */
    fun plantConfirmedFirstUploadMatching(storage: SlussenStorage) =
        storage.main.openHelper.writableDatabase.execSQL("UPDATE recovery_check SET compared_at = opened_at, confirmed_at = opened_at")

    fun everyFileUnder(directory: File): List<File> = directory.walkTopDown().filter { it.isFile }.toList()
}
