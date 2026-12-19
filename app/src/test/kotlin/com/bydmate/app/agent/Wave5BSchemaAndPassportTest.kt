package com.bydmate.app.agent

import com.bydmate.app.data.remote.diParsData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave 5B survivors after the v2 cutover (P4-T1): AgentCommandCatalog.resolveStructured
 * (all devices incl. rear seat heat), CarPassportBuilder build + liveMicroTag, and
 * stripPersonalLists dropping the places/rules segments in lockstep.
 */
class Wave5BSchemaAndPassportTest {


    private data class StructuredCase(
        val device: String,
        val target: String?,
        val action: String,
        val value: Int?,
        val expected: String,
    )




    @Test
    fun `resolveStructured maps all devices including rear seat heat`() {
        val cases = listOf(
            StructuredCase("window", "driver", "open", null, "主驾打开100"),
            StructuredCase("window", "all", "vent", null, "车窗通风"),
            StructuredCase("sunroof", null, "half", null, "天窗打开50"),
            StructuredCase("climate", null, "set_temp", 22, "设置温度22"),
            StructuredCase("climate", null, "fan", 4, "风量4"),
            StructuredCase("seat", "driver", "heat", 2, "主驾座椅加热2档"),
            StructuredCase("seat", "passenger", "vent", 0, "副驾座椅通风关闭"),
            StructuredCase("seat", "rear_left", "heat", 2, "后左座椅加热2档"),
            StructuredCase("seat", "rear_right", "heat", 0, "后右座椅加热关闭"),
            StructuredCase("steering", null, "heat", 3, "方向盘加热3档"),
            StructuredCase("light", "ambient", "on", null, "氛围灯打开"),
            StructuredCase("trunk", "rear", "open", null, "开后备箱"),
            StructuredCase("trunk", "front", "open", null, "前备箱打开"),
            StructuredCase("drive_mode", null, "sport", null, "运动模式"),
            StructuredCase("fridge", null, "cool", 4, "冰箱制冷4度"),
        )
        for (c in cases) {
            assertEquals(
                "failed for ${c.device}/${c.target}/${c.action}/${c.value}",
                c.expected,
                AgentCommandCatalog.resolveStructured(c.device, c.target, c.action, c.value),
            )
        }
    }







    @Test
    fun `CarPassportBuilder builds compact deterministic passport without live telemetry`() {
        val evInput = CarPassportInput(
            modelName = "Leopard 3",
            isHybrid = false,
            motorCount = 2,
            missingOptions = listOf("HUD"),
            distanceUnit = "km",
            pressureUnit = "bar",
            currency = "BYN",
            placeNames = listOf("Дом", "Работа"),
            enabledAutomationNames = listOf(
                "Утро", "Вечер", "Зима", "Лето", "Охрана", "Зарядка", "Багажник", "Шторка", "Обогрев",
            ),
        )
        val first = CarPassportBuilder.build(evInput)
        assertEquals(first, CarPassportBuilder.build(evInput))
        assertTrue("passport len ${first.length} > 350", first.length <= 350)
        for (token in listOf("Leopard 3", "EV", "2 motors", "missing: HUD", "km", "bar", "BYN", "Дом", "Работа", "Утро")) {
            assertTrue("expected $token in $first", first.contains(token))
        }
        assertTrue("passport must use the English CAR: prefix: $first", first.contains("CAR:"))
        assertFalse(first, first.contains("АВТО:"))
        assertFalse(first.contains("%"))
        assertFalse(first.contains("km/h"))
        assertFalse(first.contains("charging"))
        assertFalse(Regex("""\b\d{2}:\d{2}\b""").containsMatchIn(first))

        val hybrid = CarPassportBuilder.build(CarPassportInput(
            modelName = "Leopard 5",
            isHybrid = true,
            motorCount = 2,
            missingOptions = emptyList(),
            distanceUnit = "km",
            pressureUnit = "bar",
            currency = "BYN",
            placeNames = emptyList(),
            enabledAutomationNames = emptyList(),
        ))
        assertTrue(hybrid.contains("Leopard 5"))
        assertTrue(hybrid.contains("hybrid"))
    }








    @Test
    fun `liveMicroTag uses English kmh and charging units`() {
        val moving = CarPassportBuilder.liveMicroTag(
            diParsData(speed = 45, soc = 68, chargeGunState = 0),
        )
        assertTrue(moving, moving?.contains("km/h") == true)
        assertFalse(moving, moving?.contains("км/ч") == true)
        val charging = CarPassportBuilder.liveMicroTag(
            diParsData(speed = 0, soc = 68, chargeGunState = 2),
        )
        assertTrue(charging, charging?.contains("charging") == true)
        assertFalse(charging, charging?.contains("зарядка") == true)
    }

    @Test
    fun `stripPersonalLists drops English places and rules segments in lockstep`() {
        val passport = CarPassportBuilder.build(CarPassportInput(
            modelName = "Leopard 3",
            isHybrid = false,
            motorCount = 1,
            missingOptions = listOf("HUD"),
            distanceUnit = "miles",
            pressureUnit = "psi",
            currency = "USD",
            placeNames = listOf("Дом", "Работа"),
            enabledAutomationNames = listOf("Утро"),
        ))
        assertTrue(passport, passport.contains("CAR:"))
        assertTrue(passport, passport.contains("1 motor"))
        assertTrue(passport, passport.contains("missing: HUD"))
        assertTrue(passport, passport.contains("units: miles, psi, USD"))
        assertTrue(passport, passport.contains("places:"))
        assertTrue(passport, passport.contains("rules:"))
        val stripped = CarPassportBuilder.stripPersonalLists(passport)
        assertTrue(stripped, stripped.contains("CAR:"))
        assertTrue(stripped, stripped.contains("missing:"))
        assertTrue(stripped, stripped.contains("units:"))
        assertFalse(stripped, stripped.contains("places:"))
        assertFalse(stripped, stripped.contains("rules:"))
        assertFalse(stripped, stripped.contains("Дом"))
        assertFalse(stripped, stripped.contains("Утро"))
    }
}
