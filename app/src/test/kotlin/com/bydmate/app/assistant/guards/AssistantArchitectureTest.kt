package com.bydmate.app.assistant.guards

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Architecture guard (plan Appendix C, P1-T1):
 * - the assistant sources never import the v1 delete set;
 * - capabilities never import the ui layer or the services layer;
 * - every type in the ports package is an interface declaration in its file, with no
 *   port implementation class hiding there.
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
        )
    }
}
