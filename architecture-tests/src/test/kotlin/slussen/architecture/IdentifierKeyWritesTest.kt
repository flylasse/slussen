package slussen.architecture

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.architecture.Sources.failOn
import slussen.architecture.Sources.requireScope
import java.io.File

/**
 * The operator's condition on the identifier key (build-out plan §0, 2026-12-10; ADR-008 §2a, S-B-100, S-B-101): once
 * stored for a Bank Account, `bank_account.import_identifier_key` is never changed by anything, because a change would
 * upload every one of its Bank Transactions a second time. In production code only two places write it: the storage
 * operation that adds a Bank Account (ADR-002 §3 O-15, `ConnectionDao.add`, with the key the core derives in
 * `BudgetsAndBankAccounts`) and the Migration to `slussen.db` version 7 (`SlussenMigrations`). This reads the source text,
 * as the Konsist rules do (ADR-001 §6.2), and every rule is proven by a planted violation (ADR-001 §6.6).
 */
object IdentifierKeyWrites {
    /** The Migration to version 7, the only production file whose SQL writes the column. */
    const val MIGRATION = "persistence/src/main/kotlin/slussen/persistence/main/SlussenMigrations.kt"

    /** O-15's storage: its one insert of a new Bank Account sets the key. */
    const val O15_STORAGE = "persistence/src/main/kotlin/slussen/persistence/main/MainDaos.kt"

    /** Where the core derives the key of a Bank Account it adds (O-15). */
    const val O15_CORE = "core/src/main/kotlin/slussen/core/connection/BudgetsAndBankAccounts.kt"

    /** The port mapping of O-15 and the read of the stored Bank Accounts. */
    const val ROOM_STORES = "persistence/src/main/kotlin/slussen/persistence/RoomStores.kt"

    /** The entity that names the column. */
    const val ENTITY = "persistence/src/main/kotlin/slussen/persistence/main/SlussenDatabase.kt"

    /** The rule of the key and the rewrite of the Migration. */
    private val IDENTITY = setOf("core/src/main/kotlin/slussen/core/identity/IdentifierKeys.kt", "core/src/main/kotlin/slussen/core/identity/VersionTwoRewrite.kt")

    private val stringLiteral = Regex(""""(?:[^"\\\n]|\\.)*"""")
    private val assignment = Regex("""\bimportIdentifierKey\s*=(?!=)""")
    private val mutable = Regex("""\bvar\s+importIdentifierKey\b""")
    private val derivation = Regex("""\bIdentifierKeys\s*\.\s*(keyOf|unique|generated)\s*\(""")
    private val wholeEntityWrite = Regex("""@(Update|Upsert)\b|OnConflictStrategy\s*\.\s*REPLACE|@Insert\s*\([^)]*\bREPLACE\b""")

    /** Raw SQL that inserts or replaces a whole row of `bank_account`, which would write the key with every other column. */
    private val rawWholeWrite = Regex("""(?i)\b(INSERT|REPLACE)\b.*\bINTO\s+`?bank_account`?(?![\w`])""")

    /** The only statements of the Migrations' file that name the column: those of the version-7 Migration (ADR-002 §7). */
    private val MIGRATION_STATEMENTS = setOf(
        "ALTER TABLE `bank_account` ADD COLUMN `import_identifier_key` TEXT",
        "UPDATE `bank_account` SET `import_identifier_key` = ? WHERE `id` = ?",
    )

    /** The only lines that set the key, by file: O-15's derivation and insert, and the store's two mappings (a read, and O-15's write). */
    private val ASSIGNMENTS: Map<String, (String) -> Boolean> = mapOf(
        O15_CORE to { line -> line.startsWith("importIdentifierKey = IdentifierKeys.keyOf(") },
        O15_STORAGE to { line -> line == "val id = insert(bankAccount.copy(bankId = bankIdOf(bank), importIdentifierKey = key.text))" },
        ROOM_STORES to { line -> line == "importIdentifierKey = e.importIdentifierKey?.let(::IdentifierKey)," || line == "importIdentifierKey = bankAccount.importIdentifierKey.text," },
    )

    /** The only lines outside the rule itself that derive a key: O-15's in the core and its replacement in storage. */
    private val DERIVATIONS: Map<String, (String) -> Boolean> = mapOf(
        O15_CORE to { line -> line.startsWith("importIdentifierKey = IdentifierKeys.keyOf(") },
        O15_STORAGE to { line -> line.startsWith("val key = IdentifierKeys.unique(") },
    )

    private fun lineAt(code: String, index: Int): String = code.substring(code.lastIndexOf('\n', index) + 1).substringBefore('\n').trim()

    private fun lineOf(file: SourceFile, index: Int): Int = file.text.substring(0, index).count { it == '\n' } + 1

    /** Every place in [files] that could write the identifier key other than O-15 and the Migration. */
    fun violations(files: List<SourceFile>): List<String> = files.flatMap { file ->
        val code = file.code
        val path = file.relativePath
        buildList {
            // The column named in SQL: only to read it, outside the Migration; the entity names the column alone.
            stringLiteral.findAll(code).filter { "import_identifier_key" in it.value }.forEach { literal ->
                val text = literal.value.removeSurrounding("\"").trim()
                val allowed = text.startsWith("SELECT", ignoreCase = true) || (path == ENTITY && text == "import_identifier_key") ||
                    (path == MIGRATION && text in MIGRATION_STATEMENTS)
                if (!allowed) add("$file:${lineOf(file, literal.range.first)}: SQL that names import_identifier_key and does not only read it: ${literal.value}")
            }
            // The key set on a Bank Account: only where O-15 adds one, and where a stored one is read into the port's type.
            assignment.findAll(code).forEach { found ->
                if (ASSIGNMENTS[path]?.invoke(lineAt(code, found.range.first)) != true) add("$file:${lineOf(file, found.range.first)}: importIdentifierKey set outside O-15")
            }
            stringLiteral.findAll(code).filter { rawWholeWrite.containsMatchIn(it.value) }.forEach { literal ->
                add("$file:${lineOf(file, literal.range.first)}: raw SQL that writes a whole row of bank_account: ${literal.value}")
            }
            mutable.findAll(code).forEach { add("$file:${lineOf(file, it.range.first)}: a mutable importIdentifierKey") }
            // The key derived: only by O-15 and by the rule itself.
            derivation.findAll(code).forEach { found ->
                if (path !in IDENTITY && DERIVATIONS[path]?.invoke(lineAt(code, found.range.first)) != true) add("$file:${lineOf(file, found.range.first)}: an identifier key derived outside O-15 and the Migration")
            }
            // A Room write of a whole row of bank_account would write the key with every other column.
            wholeEntityWrite.findAll(code).forEach { found ->
                val declaration = code.substring(found.range.last).substringBefore("{").substringBefore("\n\n")
                if ("BankAccountEntity" in declaration && "LeftOutBankAccountEntity" !in declaration) {
                    add("$file:${lineOf(file, found.range.first)}: a whole-row write of bank_account (${found.value})")
                }
            }
        }
    }
}

@DisplayName("S-B-100, S-B-101: the identifier key is written only by O-15 and the Migration to slussen.db version 7")
class IdentifierKeyWritesTest {
    private fun planted(path: String, text: String) = SourceFile(File(Sources.repositoryRoot, path).path, text)

    @Test
    @DisplayName("The operator's condition (ADR-008 §2a): no production code but O-15 and the Migration writes bank_account.import_identifier_key; no update, no whole-row write, no second derivation")
    fun onlyO15AndTheMigrationWriteTheKey() {
        val scope = requireScope("identifier key writes", Sources.prod)
        failOn("identifier key writes", IdentifierKeyWrites.violations(scope))

        val byPath = scope.associateBy { it.relativePath }
        assertTrue("importIdentifierKey = key.text" in byPath.getValue(IdentifierKeyWrites.O15_STORAGE).code, "O-15 writes the key as it inserts the Bank Account")
        assertTrue("UPDATE `bank_account` SET `import_identifier_key`" in byPath.getValue(IdentifierKeyWrites.MIGRATION).code, "the Migration gives the keys")
        assertTrue("IdentifierKeys.keyOf(" in byPath.getValue(IdentifierKeyWrites.O15_CORE).code, "the core derives the key as it adds a Bank Account")
    }

    @Test
    @DisplayName("ADR-001 §6.6: planted writes of the key are refused: an update of the column, one split over two texts, a whole-row update or replace of bank_account, the key set or derived elsewhere, a mutable key")
    fun plantedWritesAreRefused() {
        val dao = "persistence/src/main/kotlin/slussen/persistence/main/PlantedDao.kt"
        val mapping = "core/src/main/kotlin/slussen/core/mapping/Planted.kt"
        val planted = listOf(
            planted(dao, "package slussen.persistence.main\n@Query(\"UPDATE bank_account SET import_identifier_key = :key WHERE id = :id\")\nabstract suspend fun rekey(id: Long, key: String)\n"),
            planted(dao, "package slussen.persistence.main\n@Query(\"UPDATE bank_account SET provider_reference = :r, \" + \"import_identifier_key = :k WHERE id = :id\")\nabstract suspend fun identify(id: Long, r: String, k: String)\n"),
            planted(dao, "package slussen.persistence.main\n@Update\nabstract suspend fun update(bankAccount: BankAccountEntity)\n"),
            planted(dao, "package slussen.persistence.main\n@Insert(onConflict = OnConflictStrategy.REPLACE)\nabstract suspend fun put(bankAccount: BankAccountEntity): Long\n"),
            planted(mapping, "package slussen.core.mapping\nval moved = account.copy(importIdentifierKey = IdentifierKey(\"N:fp\"))\n"),
            planted(mapping, "package slussen.core.mapping\nval key = IdentifierKeys.keyOf(offer.bankAccountFingerprint, null, null, null, null, account.generatedIdentifier)\n"),
            planted(mapping, "package slussen.core.mapping\nclass Planted { var importIdentifierKey: String? = null }\n"),
            // The review of G-47, item 4: a REPLACE through an imported constant, raw SQL that replaces a whole row of
            // bank_account, a further statement of the column in the Migrations' file, and the key set again in O-15's
            // storage or in the store's mapping.
            planted(dao, "package slussen.persistence.main\nimport androidx.room.OnConflictStrategy.Companion.REPLACE\n@Insert(onConflict = REPLACE)\nabstract suspend fun put(bankAccount: BankAccountEntity): Long\n"),
            planted(dao, "package slussen.persistence.main\n@Query(\"INSERT OR REPLACE INTO `bank_account` (id, name) VALUES (:id, :name)\")\nabstract suspend fun put(id: Long, name: String)\n"),
            planted(IdentifierKeyWrites.MIGRATION, "package slussen.persistence.main\nval MIGRATION_7_8 = \"UPDATE `bank_account` SET `import_identifier_key` = NULL\"\n"),
            planted(IdentifierKeyWrites.O15_STORAGE, "package slussen.persistence.main\nfun rekey(account: BankAccountEntity) = account.copy(importIdentifierKey = null)\n"),
            planted(IdentifierKeyWrites.ROOM_STORES, "package slussen.persistence\nfun again(e: BankAccountEntity) = e.copy(importIdentifierKey = \"G:planted\")\n"),
        )

        val found = planted.map { IdentifierKeyWrites.violations(listOf(it)) }

        assertEquals(List(planted.size) { true }, found.map { it.isNotEmpty() }, found.joinToString("\n"))
        assertEquals(
            emptyList<String>(),
            IdentifierKeyWrites.violations(
                listOf(
                    planted(dao, "package slussen.persistence.main\n@Query(\"SELECT COUNT(*) FROM bank_account WHERE import_identifier_key = :key\")\nabstract suspend fun held(key: String): Int\n"),
                    planted(dao, "package slussen.persistence.main\n@Update\nabstract suspend fun update(leftOut: LeftOutBankAccountEntity)\n"),
                ),
            ),
            "a read of the column and a whole-row write of another table are no writes of the key",
        )
    }
}
