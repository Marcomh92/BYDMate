package com.bydmate.app.assistant.fakes

import com.bydmate.app.assistant.capabilities.automations.AutomationsTool
import com.bydmate.app.assistant.capabilities.automations.CreateAutomationTool
import com.bydmate.app.assistant.capabilities.cardata.CarDataTool
import com.bydmate.app.assistant.capabilities.cardata.LogChargeTool
import com.bydmate.app.assistant.capabilities.contacts.ContactDetailsTool
import com.bydmate.app.assistant.capabilities.help.AppHelpTool
import com.bydmate.app.assistant.capabilities.media.MediaTool
import com.bydmate.app.assistant.capabilities.navigation.NavigateTool
import com.bydmate.app.assistant.capabilities.navigation.RouteStatusTool
import com.bydmate.app.assistant.capabilities.navigation.TravelTimeTool
import com.bydmate.app.assistant.capabilities.phone.CallTool
import com.bydmate.app.assistant.capabilities.places.FindChargersTool
import com.bydmate.app.assistant.capabilities.places.PlaceDetailsTool
import com.bydmate.app.assistant.capabilities.session.EndConversationTool
import com.bydmate.app.assistant.capabilities.system.SystemControlTool
import com.bydmate.app.assistant.capabilities.vehicle.VehicleControlTool
import com.bydmate.app.assistant.capabilities.vehicle.VehicleStatusTool
import com.bydmate.app.assistant.capabilities.weather.GetWeatherTool
import com.bydmate.app.assistant.capabilities.web.WebSearchTool
import com.bydmate.app.assistant.cards.CardAvailability
import com.bydmate.app.assistant.cards.CloseCardTool
import com.bydmate.app.assistant.cards.EntityCardFactory
import com.bydmate.app.assistant.cards.EntityDetailUpgrader
import com.bydmate.app.assistant.cards.ShowCardTool
import com.bydmate.app.assistant.cards.ShowInfoTool
import com.bydmate.app.assistant.cards.ShowListTool
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.memory.ForgetTool
import com.bydmate.app.assistant.memory.RememberTool
import com.bydmate.app.assistant.memory.SetPlaceTool
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolValidator
import com.bydmate.app.assistant.tools.ValidatedArgs
import com.bydmate.app.assistant.tools.ValidationResult

/** Every fake domain port in one bundle, so a test wires one object and mutates knobs. */
class FakePorts {
    val places = FakePlaceSearchPort()
    val chargers = FakeChargerPort()
    val contacts = FakeContactsPort()
    val dialer = FakeDialerPort()
    val routeLauncher = FakeRouteLauncherPort()
    val navigatorApps = FakeNavigatorAppsPort()
    val routeStatus = FakeRouteStatusPort()
    val travelTime = FakeTravelTimePort()
    val location = FakeLocationPort()
    val weather = FakeWeatherPort()
    val vehicle = FakeVehiclePort()
    val carData = FakeCarDataPort()
    val media = FakeMediaPort()
    val system = FakeSystemPort()
    val webSearch = FakeWebSearchPort()
    val automations = FakeAutomationPort()
    val appHelp = FakeAppHelpPort()
    val memory = FakeMemoryPort()
    val savedPlaces = FakeSavedPlacesPort()

    /** Seeds the memory with the horse-ready home slot (unset by default for home_not_set tests). */
    fun seedHome() {
        memory.seedSlot(Section5Fixtures.homeSlot)
    }

    fun seedWork() {
        memory.seedSlot(Section5Fixtures.workSlot)
    }
}

/** The full 26 production tools bound to fake ports (card tools always available). */
fun realTools(
    ports: FakePorts,
    factory: EntityCardFactory = EntityCardFactory(routes = ports.routeStatus),
    upgrader: EntityDetailUpgrader = EntityDetailUpgrader.None,
    cardAvailability: CardAvailability = CardAvailability.AlwaysOn,
    isHybrid: () -> Boolean = { false },
): List<Tool> = listOf(
    PlaceDetailsTool(ports.places),
    FindChargersTool(ports.chargers),
    ContactDetailsTool(ports.contacts),
    CallTool(ports.contacts, ports.places, ports.dialer),
    NavigateTool(
        ports.routeLauncher, ports.memory, ports.savedPlaces, ports.contacts,
        AssistantSettings(FakeSharedPreferences()),
    ),
    RouteStatusTool(ports.routeStatus),
    TravelTimeTool(
        ports.travelTime, ports.routeLauncher, ports.memory, ports.savedPlaces, ports.contacts,
        AssistantSettings(FakeSharedPreferences()),
    ),
    GetWeatherTool(ports.weather),
    VehicleStatusTool(ports.vehicle, isHybrid),
    VehicleControlTool(ports.vehicle),
    CarDataTool(ports.carData),
    LogChargeTool(ports.carData),
    MediaTool(ports.media),
    SystemControlTool(ports.system),
    WebSearchTool(ports.webSearch),
    RememberTool(ports.memory),
    ForgetTool(ports.memory),
    SetPlaceTool(ports.memory, ports.savedPlaces, ports.location),
    ShowCardTool(factory = factory, upgrader = upgrader, availability = cardAvailability),
    ShowListTool(factory = factory, availability = cardAvailability),
    ShowInfoTool(availability = cardAvailability),
    CloseCardTool(availability = cardAvailability),
    AutomationsTool(ports.automations),
    CreateAutomationTool(ports.automations),
    AppHelpTool(ports.appHelp),
    EndConversationTool(),
)

/** Validates [argumentsJson] against [tool]'s schema, failing the test on invalid input. */
fun validatedArgs(tool: Tool, argumentsJson: String): ValidatedArgs {
    val result = ToolValidator.validate(tool.schema, argumentsJson)
    check(result is ValidationResult.Valid) {
        "Expected valid args for ${tool.name}, got ${(result as? ValidationResult.Invalid)?.hint}"
    }
    return (result as ValidationResult.Valid).args
}
