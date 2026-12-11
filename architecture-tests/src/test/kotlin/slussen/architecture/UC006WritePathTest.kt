package slussen.architecture

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.architecture.Sources.failOn
import slussen.architecture.Sources.requireScope
import slussen.pluginapi.testfixtures.UseCase

/**
 * UC-006 BR-001 with ADR-007 §7, on the compiled classes: the one path to the Budget App part's writer goes through a
 * confirmed Upload Plan. B-04 keeps the raw writer inside `AdmittedBudgetAppWriter`; this test adds that the admitted
 * writer is built only by `Uploads`, which holds the confirmation, and called only by `UploadExecutor`; that a
 * `WritePermit` is built only by the `OperationCoordinator`, and asked for only by `Uploads`. A planted violation proves
 * that the check finds one.
 */
@DisplayName("UC-006: Upload to the Budget App, the one write path")
class UC006WritePathTest {

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("BR-001: no code reaches the Budget App writer except through a confirmed plan's write permit")
    fun oneWritePath() {
        val scope = requireScope("UC-006 write path", Classes.all.filter { it.module == "core" })
        failOn("UC-006 write path", writePathViolations(scope))
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("BR-001: the write path check finds a planted call of the admitted writer, a planted write permit and a planted request for one")
    fun findsAPlantedViolation() {
        val executor = ClassFacts("core", "slussen/core/upload/UploadExecutor").apply { invocations += ADMITTED to "create" }
        val uploads = ClassFacts("core", "slussen/core/upload/Uploads").apply {
            invocations += ADMITTED to "<init>"
            invocations += COORDINATOR to "writePermit"
        }
        val planted = ClassFacts("core", "slussen/core/fetch/Planted").apply {
            invocations += ADMITTED to "create"
            invocations += PERMIT to "<init>"
            invocations += COORDINATOR to "writePermit"
        }
        assertEquals(
            listOf(
                "slussen/core/fetch/Planted calls $COORDINATOR.writePermit",
                "slussen/core/fetch/Planted calls $PERMIT.<init>",
                "slussen/core/fetch/Planted calls $ADMITTED.create",
            ),
            writePathViolations(listOf(executor, uploads, planted)),
        )
    }
}

private const val ADMITTED = "slussen/core/upload/AdmittedBudgetAppWriter"
private const val PERMIT = "slussen/core/operation/WritePermit"
private const val COORDINATOR = "slussen/core/operation/OperationCoordinator"

/** Who may call what on the write path, by the class (and its nested and lambda classes) that may. */
private val ALLOWED: Map<Pair<String, String>, String> = mapOf(
    (ADMITTED to "create") to "slussen/core/upload/UploadExecutor",
    (ADMITTED to "clear") to "slussen/core/upload/UploadExecutor",
    (ADMITTED to "resolvedFor") to "slussen/core/upload/UploadExecutor",
    (ADMITTED to "<init>") to "slussen/core/upload/Uploads",
    (PERMIT to "<init>") to COORDINATOR,
    (COORDINATOR to "writePermit") to "slussen/core/upload/Uploads",
)

/** Every call on the write path from a class other than the one allowed to make it. */
fun writePathViolations(classes: List<ClassFacts>): List<String> = classes.flatMap { cls ->
    cls.invocations.filter { call ->
        val allowed = ALLOWED[call.first to call.second.substringBefore('$')] ?: return@filter false
        cls.name != allowed && !cls.name.startsWith("$allowed$") && cls.name != call.first && !cls.name.startsWith("${call.first}$")
    }.map { (owner, name) -> "${cls.name} calls $owner.$name" }
}.sorted()
