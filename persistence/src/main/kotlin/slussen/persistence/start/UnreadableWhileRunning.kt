package slussen.persistence.start

import slussen.core.port.FirstUploadMatchingCause
import slussen.persistence.SlussenDatabases
import slussen.persistence.UnreadableStoredData
import java.io.File

/**
 * ADR-002 §8 step 4: what the running process records, before it ends, when it finds stored data unreadable, so that
 * the next start does not go on with that data. For `slussen.db` it writes the start intent with the cause Last Good
 * Copy, written as every start intent is, and a second line that makes the next start set that file aside whatever its
 * own check finds (§8 step 3). For `device.db` or `journal.db` it writes no start intent: it adds the file's name to a
 * list the next start reads, which sets that file aside and names it as §8 step 5 says, with no First Upload Matching.
 * A part it does not know is treated as `slussen.db`, the reading that holds every Upload back.
 */
class UnreadableWhileRunning(private val files: StartFiles, private val flushDirectory: (File) -> Unit = ::flushDirectoryOf) {
    @Synchronized
    fun record(found: UnreadableStoredData) {
        when (found.part) {
            SlussenDatabases.DEVICE_FILE, SlussenDatabases.JOURNAL_FILE -> recordFound(found.part)
            else -> recordMain()
        }
    }

    private fun recordMain() {
        // ADR-002 §3 O-17: Start Over's record is kept as it is; the next start deletes everything, the unreadable data too.
        if (startOverRecorded()) return
        // UC-006 BR-017: The obligation to open a First Upload Matching is stored before the process ends.
        writeIntentDurably(files, "${FirstUploadMatchingCause.LastGoodCopy.text}\n$UNREADABLE_WHILE_RUNNING_LINE\n", flushDirectory)
    }

    private fun recordFound(name: String) {
        val names = (foundBefore() + name).distinct()
        writeDurably(files.unreadableFoundTemporary, names.joinToString("\n") + "\n")
        check(files.unreadableFoundTemporary.renameTo(files.unreadableFound)) { "Could not record the unreadable file." }
        files.unreadableFound.parentFile?.let(flushDirectory)
    }

    private fun foundBefore(): List<String> =
        if (files.unreadableFound.exists()) files.unreadableFound.readText(Charsets.UTF_8).lines().map { it.trim() }.filter { it.isNotEmpty() } else emptyList()

    private fun startOverRecorded(): Boolean {
        if (!files.intent.exists()) return false
        val lines = files.intent.readText(Charsets.UTF_8).lines()
        return lines.firstOrNull()?.trim() == FirstUploadMatchingCause.NewInstallation.text && lines.getOrNull(1)?.trim() == START_OVER_LINE
    }

    companion object {
        /** The recorder of the app's files: `slussen.db` in its database directory, the rest in `noBackupFilesDir` (ADR-002 §1). */
        fun of(context: android.content.Context): UnreadableWhileRunning =
            UnreadableWhileRunning(StartFiles(SlussenDatabases.mainFile(context).parentFile!!, context.noBackupFilesDir))
    }
}
