package com.suibian.app

import com.suibian.app.ui.home.HomePlan
import com.suibian.app.ui.home.HomeState
import com.suibian.app.ui.home.WeatherInspection
import com.suibian.app.ui.home.isFutureWeatherDeparture
import java.time.OffsetDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeWeatherTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val plan = HomePlan.from(obj("""{"plan_id":"weather","date":"2026-11-29","nodes":[],"edges":[]}"""), json)

    @Test
    fun `weather request uses the full plan and offset without changing ordinary inspection`() {
        val now = OffsetDateTime.parse("2026-11-29T08:00:01+08:00")
        val body = plan.inspectionRequest(481, now)
        assertEquals(plan.graph, body["plan"])
        assertEquals("481", body["depart_min"].toString())
        assertEquals("true", body["use_weather"].toString())
        assertEquals("\"2026-11-29T08:00:01+08:00\"", body["now"].toString())
        assertNull(plan.inspectionRequest(481)["use_weather"])
        assertFalse(isFutureWeatherDeparture(plan.summary.date, 480, now))
        assertTrue(isFutureWeatherDeparture(plan.summary.date, 481, now))
        assertFalse(isFutureWeatherDeparture(null, 481, now))
    }

    @Test
    fun `partial unavailable and unknown weather do not expose a complete probability`() {
        for (status in listOf("partial", "unavailable", "unknown")) {
            val output = WeatherInspection.from(obj("""{"sim":{"p_all":0.9},"weather":{"status":"$status"}}"""), json)
            assertNull(output.inspection)
            assertNull(output.weather.bikeAvailable)
        }
    }

    @Test
    fun `blocked weather retains edge sources and nullable arrival and clears on departure change`() {
        val output = WeatherInspection.from(obj("""
            {"sim":{"p_all":0,"per_node":[{"node":"n1","arrive_p90":null}]},"weather":{
              "status":"blocked","bike_available":false,"blocked_edges":["e1"],
              "sources":{"e1":{"attributions":["QWeather"]}}}}
        """), json)
        assertEquals(false, output.weather.bikeAvailable)
        assertEquals(listOf("e1"), output.weather.blockedEdges)
        assertEquals(listOf("QWeather"), output.weather.sources.getValue("e1").attributions)
        assertNull(output.inspection?.perNode?.single()?.arrivalP90)
        val state = HomeState().withPlan(plan).copy(weatherInspection = output)
        assertNull(state.withDeparture(481).weatherInspection)
    }

    private fun obj(source: String) = json.parseToJsonElement(source).jsonObject
}
