package com.bydmate.app.assistant.guards

import com.bydmate.app.assistant.ports.AssistantContract
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.phonelink.protocol.Limits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Architecture guard (plan Appendix C, P1-T1):
 * - the assistant sources never import the v1 delete set;
 * - capabilities never import the ui layer or the services layer;
 * - every listed domain port is declared as an interface in the ports package, with no
 *   port implementation class hiding there (the ports package also legitimately holds
 *   data/enum/sealed types, which this guard does not forbid).
 *
 * P14-U3C (plan Section 7) extends the guard to the phonelink package tree:
 * - the phonelink/protocol package (the pure contract car role) carries no
 *   `android.*`/`androidx.*` imports;
 * - the assistant package tree does not import phonelink/protocol internals — the
 *   assistant uses ports, not protocol internals. Currently zero such imports exist
 *   (the guard passes); the protocol constants the assistant still needs live in
 *   `assistant/ports/AssistantContract.kt`, pinned value-for-value against
 *   `ContractNames`/`Limits` by the drift test below so the ban cannot silently
 *   become wire drift. The ban in that guard covers only the protocol slice; concrete
 *   `phonelink.*` confinement to the adapter layer is enforced by the wider guard below.
 *
 * W-19b / TST-12 widens the ban: no `phonelink.*` import anywhere in the assistant tree
 * outside the adapter layer (ports signatures and services implementations), and the
 * capability tree carries none.
 */
class AssistantArchitectureTest {

    private val sourceRoot: File by lazy {
        listOf(
            File("app/src/main/kotlin/com/bydmate/app"),
            File("src/main/kotlin/com/bydmate/app"),
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate main source root from user.dir=${System.getProperty("user.dir")}")
    }

    private fun kotlinFiles(relativeDir: String): List<File> {
        val dir = File(sourceRoot, relativeDir)
        return if (!dir.isDirectory) {
            emptyList()
        } else {
            dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.sortedBy { it.path }.toList()
        }
    }

    private fun importsOf(file: File): List<String> =
        file.readText(Charsets.UTF_8).lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("import ") }
            .map { it.removePrefix("import ").substringBefore(" as ").trim() }
            .toList()

    @Test
    fun `assistant sources do not import the v1 delete set`() {
        val files = kotlinFiles("assistant")
        assertTrue("Expected assistant sources, found ${files.size}", files.size >= 20)
        val violations = mutableListOf<String>()
        for (file in files) {
            for (imported in importsOf(file)) {
                val simpleName = imported.substringAfterLast('.')
                when {
                    DELETE_SET_PACKAGES.any { imported.startsWith(it) } ->
                        violations += "${file.path}: imports deleted package $imported"
                    simpleName.startsWith("CardOverlay") || simpleName.startsWith("ChoiceOverlay") ->
                        violations += "${file.path}: imports deleted overlay type $imported"
                    simpleName in DELETE_SET_TYPES ->
                        violations += "${file.path}: imports deleted type $imported"
                }
            }
        }
        assertTrue(
            "Delete-set imports in assistant/**:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }

    @Test
    fun `capabilities do not import ui or services`() {
        val files = kotlinFiles("assistant/capabilities")
        assertTrue("Expected capability sources, found ${files.size}", files.size >= 10)
        val violations = mutableListOf<String>()
        for (file in files) {
            for (imported in importsOf(file)) {
                if (imported.startsWith("com.bydmate.app.ui.") ||
                    imported.startsWith("com.bydmate.app.assistant.services.")
                ) {
                    violations += "${file.path}: imports $imported"
                }
            }
        }
        assertTrue(
            "Forbidden capability imports:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }

    @Test
    fun `phonelink protocol sources carry no android imports`() {
        // Plan Section 7: phonelink/protocol is the pure JVM contract role (framing,
        // crypto, envelope) shared by construction with the phone side — an android.*
        // or androidx.* import would break that and the LP.14 vector tests on the JVM.
        val protocolFiles = kotlinFiles("phonelink/protocol")
        assertTrue("Expected phonelink/protocol sources, found ${protocolFiles.size}", protocolFiles.size >= 20)
        val allPhonelink = kotlinFiles("phonelink")
        assertTrue("Expected phonelink sources, found ${allPhonelink.size}", allPhonelink.size >= 50)
        val violations = mutableListOf<String>()
        for (file in protocolFiles) {
            for (imported in importsOf(file)) {
                if (imported.startsWith("android.") || imported.startsWith("androidx.")) {
                    violations += "${file.path}: imports Android $imported"
                }
            }
        }
        assertTrue(
            "Android imports in phonelink/protocol/**:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }

    @Test
    fun `assistant sources do not import phonelink protocol internals`() {
        // Plan Section 7: the assistant package tree uses ports, not phonelink internals. The
        // protocol package is the narrowest, unambiguous slice of that rule (limits and
        // contract names are contract constants, not assistant-facing port types), and it
        // currently holds: zero matching imports in the assistant tree. The mirrored constants
        // live in assistant/ports/AssistantContract.kt instead. Concrete phonelink.* types
        // appear only in the adapter layer (ports signatures, services implementations);
        // the wider confinement is enforced by the next guard — this guard enforces only
        // the protocol-internals slice, everywhere in the assistant tree.
        val files = kotlinFiles("assistant")
        assertTrue("Expected assistant sources, found ${files.size}", files.size >= 20)
        val violations = mutableListOf<String>()
        for (file in files) {
            for (imported in importsOf(file)) {
                if (imported.startsWith("com.bydmate.app.phonelink.protocol.")) {
                    violations += "${file.path}: imports protocol internal $imported"
                }
            }
        }
        assertTrue(
            "Phonelink protocol imports in assistant/** (use ports):\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }

    @Test
    fun `assistant sources do not import phonelink outside ports and services`() {
        // TST-12 end state: the whole phonelink package is banned outside the adapter
        // layer (ports signatures and services implementations); capabilities and the
        // rest of the assistant tree go through the port types.
        val files = kotlinFiles("assistant")
        assertTrue("Expected assistant sources, found ${files.size}", files.size >= 20)
        val violations = mutableListOf<String>()
        var scanned = 0
        for (file in files) {
            val path = file.path.replace('\\', '/')
            if (path.contains("/assistant/ports/") || path.contains("/assistant/services/")) continue
            scanned++
            for (imported in importsOf(file)) {
                if (imported.startsWith("com.bydmate.app.phonelink.")) {
                    violations += "${file.path}: imports phonelink outside ports/services: $imported"
                }
            }
        }
        assertTrue("Non-adapter assistant scan looks vacuous, scanned $scanned files", scanned >= 20)
        assertTrue(
            "Phonelink imports outside ports/services (use the port types):\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }

    @Test
    fun `AssistantContract constants equal the protocol contract constants`() {
        // AssistantContract.kt declares its values "must stay equal" to the protocol
        // ContractNames/Limits. The import ban above removed compile-time coupling, so
        // this pin is the only thing standing between the mirror and silent wire drift.
        assertEquals(ContractNames.CAP_MESSAGES, AssistantContract.CAP_MESSAGES)
        assertEquals(ContractNames.CAP_CALENDAR, AssistantContract.CAP_CALENDAR)
        assertEquals(ContractNames.CAP_CALLS, AssistantContract.CAP_CALLS)
        assertEquals(ContractNames.CAP_CALL_LOG, AssistantContract.CAP_CALL_LOG)
        assertEquals(Limits.CALENDAR_EVENTS_LIMIT_DEFAULT, AssistantContract.CALENDAR_EVENTS_LIMIT_DEFAULT)
        assertEquals(Limits.CALENDAR_EVENTS_LIMIT_MAX, AssistantContract.CALENDAR_EVENTS_LIMIT_MAX)
        assertEquals(Limits.CALENDAR_WINDOW_MAX_MS, AssistantContract.CALENDAR_WINDOW_MAX_MS)
    }

    @Test
    fun `every domain port is declared as an interface`() {
        val files = kotlinFiles("assistant/ports")
        assertEqualsFiles(files)
        val violations = mutableListOf<String>()
        for (name in EXPECTED_PORTS) {
            val declared = files.any { file ->
                Regex("\\binterface\\s+$name\\b").containsMatchIn(file.readText(Charsets.UTF_8))
            }
            if (!declared) violations += "Port $name is not declared as an interface"
        }
        for (file in files) {
            val text = file.readText(Charsets.UTF_8)
            val impl = Regex("\\bclass\\s+\\w*Port\\b").find(text)
            if (impl != null) {
                violations += "${file.path}: port implementation ${impl.value} must live in services"
            }
            val implBySupertype = Regex(
                "(?m)^\\s*(?:data\\s+|sealed\\s+)?(?:class|object)\\s+\\w+\\b[^{;]*:\\s*[A-Z][\\w.]*Port\\b",
            ).find(text)
            if (implBySupertype != null) {
                violations += "${file.path}: port implementation ${implBySupertype.value} must live in services"
            }
        }
        assertTrue("Port interface violations:\n${violations.joinToString("\n")}", violations.isEmpty())
    }

    private fun assertEqualsFiles(files: List<File>) {
        assertTrue(
            "Expected at least ${EXPECTED_PORTS.size} port files, found ${files.size}",
            files.size >= EXPECTED_PORTS.size,
        )
    }

    private companion object {
        val DELETE_SET_PACKAGES = listOf(
            "com.bydmate.app.agent.cards.",
            "com.bydmate.app.agent.choice.",
            "com.bydmate.app.agent.context.",
        )

        /** Simple names of Appendix C "swap and delete" types (files, packages' classes, DI modules). */
        val DELETE_SET_TYPES = setOf(
            "AgentOrchestrator", "AgentTurnGate", "SessionSurfaceLease", "AssistantOutput",
            "DayMemory", "DriverMemory", "AgentTools", "AgentToolSchemas", "AgentFeatureTools",
            "AgentToolContributor", "ToolResultContract", "AgentToolErrorCode", "AgentTrace",
            "AgentHealthAndStatusTools", "BraveToolContributor",
            "PlaceCandidateStore", "PlaceCallFlow", "PlaceDetailsToolContributor", "PlaceDetailsSchemas",
            "PlaceCallDispatcher", "ContactCallDispatcher", "CallToolContributor", "CallToolSchemas",
            "ContactCallFlow", "ContactsToolContributor", "ContactsToolSchemas", "ContactResults",
            "DriverMemoryAliasResolver",
            "PoiToolContributor", "PoiPresentation", "PoiToolSchemas", "PoiDisplayWords", "PoiKinds",
            "NavigationToolContributor", "NavigationToolSchemas", "RouteFactsJson",
            "CardActionFeedback",
            "AgentFeatureToolsModule", "BraveContributorModule", "CallContributorModule",
            "ContactsContributorModule", "ContextContributorModule", "NavigationContributorModule",
            "PlaceContributorModule", "PoiContributorModule", "CardPresenterModule",
            "ChoiceClockModule", "ChoiceContributorModule", "ChoicePresenterModule",
        )

        val EXPECTED_PORTS = listOf(
            "PlaceSearchPort", "ChargerPort", "ContactsPort", "DialerPort", "RouteLauncherPort",
            "NavigatorAppsPort", "RouteStatusPort", "TravelTimePort", "LocationPort", "WeatherPort",
            "VehiclePort", "CarDataPort", "MediaPort", "SystemPort", "WebSearchPort",
            "AutomationPort", "AppHelpPort", "MemoryPort", "SavedPlacesPort",
            // v3 ports (P14-U3C): the phone calendar port and the link-state pull seam.
            "CalendarPort", "PhoneLinkStatePort",
            // v3 capability ports (P14-U3): clean read/action seams between capabilities and services.
            "CalendarReadPort", "MessagesPort", "ReminderPort", "CallHistoryPort",
        )
    }
}
