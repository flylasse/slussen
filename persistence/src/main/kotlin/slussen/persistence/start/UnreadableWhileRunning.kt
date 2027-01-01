package slussen.persistence.start

import slussen.core.port.FirstUploadMatchingCause
import slussen.core.port.StoredPart
import slussen.persistence.SlussenDatabases
import slussen.persistence.StoppedParts
import slussen.persistence.UnreadableStoredData
import java.io.File

/** What the process does once the running app recorded unreadable stored data (ADR-002 §8 step 4). */
enum class AfterRecord {
    /** `slussen.db`, the first record since a normal start: the process ends and the app is opened again in the foreground. */
    EndAndReopen,

    /** `slussen.db` again with no normal start between (S-B-109): the process ends and the app is not opened again. */
    EndOnly,

    /** `device.db` or `journal.db` (S-B-110): its writes stopped; the process ends once no Upload is being written. */
    EndWhenNoUploadIsWritten,
}

/** The parts the running app recorded as unreadable for the next start, from the list it keeps; a line it does not know is left out. */
internal fun readFoundWhileRunning(files: StartFiles): Set<StoredPart> =
    if (!files.unreadableFound.isFile) {
        emptySet()
    } else {
        files.unreadableFound.readText(Charsets.UTF_8).lines().mapNotNull { line -> StoredPart.entries.firstOrNull { it.name == line.trim() } }.toSet()
    }

/**
 * ADR-002 §8 step 4: what the running process records, before it ends, when it finds stored data unreadable, so that
 * the next start does not go on with that data. For `slussen.db` it writes the start intent with the cause Last Good
 * Copy, written as every start intent is, and a second line that makes the next start set that file aside whatever its
 * own check finds (§8 step 3); a second record with no normal start between writes none (S-B-109). For `device.db` or
 * `journal.db` it writes no start intent: it stops that part's writes and adds the part to a list the next start reads,
 * which sets that file aside and names it as §8 step 5 says, with no First Upload Matching (S-B-110).
 */
class UnreadableWhileRunning(
    private val files: StartFiles,
    private val flushDirectory: (File) -> Unit = ::flushDirectoryOf,
    private val stop: (StoredPart) -> Unit = StoppedParts::stop,
) {
    /** Records [found]; what it returns says how the process ends. A record that fails throws, and the app is not opened again. */
    fun record(found: UnreadableStoredData): AfterRecord = when (found.part) {
        StoredPart.TransactionsDecisionsAndSettings -> synchronized(StartIntentLock) { recordMain() }
        StoredPart.CredentialsConsentsAndOfferedBankAccounts, StoredPart.DecisionJournal -> {
            // ADR-002 §8 step 4 (S-B-110): the part's writes stop at once, before anything else, so none goes on that data.
            stop(found.part)
            synchronized(this) { recordFound(found.part) }
            AfterRecord.EndWhenNoUploadIsWritten
        }
    }

    private fun recordMain(): AfterRecord {
        // ADR-002 §3 O-17: Start Over's record is kept as it is; the next start deletes everything, the unreadable data too.
        if (startOverRecorded()) return AfterRecord.EndAndReopen
        // S-B-109: a second record with no normal start between goes only as far as the next start's own check, never in a loop.
        if (files.unreadableWhileRunning.exists()) return AfterRecord.EndOnly
        writeDurably(files.unreadableWhileRunning, "${FirstUploadMatchingCause.LastGoodCopy.text}\n")
        // UC-006 BR-017: The obligation to open a First Upload Matching is stored before the process ends.
        writeIntentDurably(files, "${FirstUploadMatchingCause.LastGoodCopy.text}\n$UNREADABLE_WHILE_RUNNING_LINE\n", flushDirectory, files.runningIntentTemporary)
        return AfterRecord.EndAndReopen
    }

    private fun recordFound(part: StoredPart) {
        val parts = (readFoundWhileRunning(files) + part).sortedBy { it.ordinal }
        writeDurably(files.unreadableFoundTemporary, parts.joinToString("\n") { it.name } + "\n")
        check(replaceWith(files.unreadableFoundTemporary, files.unreadableFound)) { "Could not record the unreadable part." }
        files.unreadableFound.parentFile?.let(flushDirectory)
    }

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
