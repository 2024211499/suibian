package com.suibian.app

import com.suibian.app.ui.home.HomePlan
import com.suibian.app.ui.home.HomeState
import com.suibian.app.ui.home.PlanInspection
import com.suibian.app.ui.home.RainComparison
import com.suibian.app.ui.home.RouteRefresh
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class HomeRefreshTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val plan = HomePlan.from(obj("""
        {"plan_id":"local","version":4,"nodes":[],"future":"keep",
         "edges":[{"id":"a","from":"origin","to":"visit","mode":"walk","eta_min":10,"extra":"keep"},
                  {"id":"b","from":"visit","eta_min":22}]}
    """), json)

    @Test
    fun `refresh merges by existing edge ID and keeps unknown graph fields without changing version`() {
        val result = RouteRefresh.from(obj("""
            {"plan_patch":{"edges":[{"id":"a","eta_min":11,"from":"wrong","mode":"drive",
                                       "src":{"tag":"amap_route","fetched_at":"now"}},
                                      {"id":"unknown","eta_min":5}]},
             "changed":["a","unknown"],"weather":{"status":"partial","hourly_precip_mm":0,
             "bike_available":null,"attributions":["QWeather"]},"errors":[{"field":"minutely","code":"WEATHER_STALE"}]}
        """), plan, json)
        assertEquals(4, result.plan.summary.version)
        assertEquals(plan.graph["future"], result.plan.graph["future"])
        assertEquals(plan.graph["nodes"], result.plan.graph["nodes"])
        assertEquals(listOf("a", "b"), result.plan.summary.edges.map { it.id })
        assertEquals("origin", result.plan.summary.edges[0].from)
        assertEquals("walk", result.plan.summary.edges[0].mode)
        assertEquals(11.0, result.plan.summary.edges[0].etaMinutes)
        assertEquals("now", result.plan.summary.edges[0].source?.fetchedAt)
        assertEquals(plan.summary.edges[1], result.plan.summary.edges[1])
        assertEquals(listOf("b"), result.details.unrefreshedEdges)
        assertEquals(listOf("a"), result.details.changed)
        assertEquals(0.0, result.details.weather.hourlyPrecipitation)
        assertNull(result.details.weather.bikeAvailable)
        assertEquals("WEATHER_STALE", result.details.errors.single().code)
    }

    @Test
    fun `same ETA still refreshes the source and invalidates attached evidence`() {
        val result = RouteRefresh.from(obj("""
            {"plan_patch":{"edges":[{"id":"a","eta_min":10,"src":{"tag":"amap_route","fetched_at":"new"}}]},"changed":[]}
        """), plan, json)
        val inspection = PlanInspection(0.75)
        val previous = HomeState().withPlan(plan, isSaved = true).copy(
            inspection = inspection, rain = RainComparison(4, inspection, inspection, emptyList(), emptyList()),
        )
        val refreshed = previous.withRouteRefresh(result)
        assertNull(refreshed.inspection)
        assertNull(refreshed.weatherInspection)
        assertNull(refreshed.rain)
        assertEquals("new", refreshed.plan?.summary?.edges?.first()?.source?.fetchedAt)
        assertFalse(refreshed.matchesPlanInputs(plan, previous.departureMinute))
    }

    private fun obj(source: String) = json.parseToJsonElement(source).jsonObject
}
