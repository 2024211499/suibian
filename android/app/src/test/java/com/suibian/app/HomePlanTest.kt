package com.suibian.app

import com.suibian.app.ui.home.HomePlan
import com.suibian.app.ui.home.HomeState
import com.suibian.app.ui.home.ParseResponse
import com.suibian.app.ui.home.PlanInspection
import com.suibian.app.ui.home.RainComparison
import com.suibian.app.ui.home.formatPlanArrival
import com.suibian.app.ui.home.parseDepartureMinute
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HomePlanTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `incomplete drafts keep null and missing fields and get local defaults`() {
        val drafts = listOf(
            """{"plan_id":"draft","title":null,"date":null,"nodes":[],"edges":[],"future_field":{"keep":true}}""",
            """{"plan_id":"draft","nodes":[],"edges":[],"future_field":{"keep":true}}""",
        )
        drafts.forEach { input ->
            val original = objectFrom(input)
            val draft = HomePlan.from(original, json)
            val saved = draft.toEntity(updatedAt = 10, accountKey = "test-account")
            assertEquals("未命名计划", draft.summary.displayTitle)
            assertNull(draft.summary.date)
            assertEquals(1, saved.version)
            assertEquals("DRAFT", saved.status)
            assertEquals(original, objectFrom(saved.json))
            assertEquals(original, HomePlan.from(objectFrom(saved.json), json).inspectionRequest(420)["plan"])
        }
    }

    @Test
    fun `plan retains complete graph and server version when saved and inspected`() {
        val graph = objectFrom(
            """{
                "plan_id":"p_demo01","version":3,"status":"DRAFT","title":"明早赶课","date":"2026-12-05",
                "nodes":[{"id":"n0","name":"宿舍"},{"id":"n1","name":"三教","window":{"latest":"08:00"}}],
                "edges":[{"id":"e1","from":"n0","to":"n1","eta_min":15}],"constraints":[]
            }""",
        )
        val plan = HomePlan.from(graph, json)
        val saved = plan.toEntity(updatedAt = 10, accountKey = "test-account")
        assertEquals("p_demo01", saved.planId)
        assertEquals(3, saved.version)
        assertEquals("08:00", plan.summary.nodes.last().window?.latest)
        val reopened = HomePlan.from(objectFrom(saved.json), json)
        assertEquals(graph, reopened.inspectionRequest(420)["plan"])
        assertEquals("420", reopened.inspectionRequest(420)["depart_min"].toString())
        val rainRequest = requireNotNull(reopened.rainRequest(420, 15))
        assertEquals(graph, rainRequest["plan"])
        assertEquals("420", rainRequest["depart_min"].toString())
        assertEquals(
            objectFrom("""{"kind":"route_delay","data":{"edge_id":"e1","delay_min":15}}"""),
            rainRequest["trigger"],
        )
    }

    @Test
    fun `zero probability remains distinct from unavailable latest departure`() {
        val inspection = PlanInspection.from(
            objectFrom("""{"sim":{"p_all":0.0,"depart_by":null},"evidence":{}}"""),
            json,
        )
        assertEquals(0.0, inspection.probability, 0.0)
        assertNull(inspection.departBy)
    }

    @Test
    fun `departure input accepts a 24 hour time and rejects malformed values`() {
        assertEquals(450, parseDepartureMinute("07:30"))
        assertEquals(450, parseDepartureMinute(" 7:30 "))
        assertEquals(0, parseDepartureMinute("00:00"))
        assertEquals(1439, parseDepartureMinute("23:59"))
        listOf("", "24:00", "12:60", "7:5", "07:30:00", "12pm").forEach {
            assertNull(parseDepartureMinute(it))
        }
    }

    @Test
    fun `rechecks use custom departure and delay on the same starting leg`() {
        val graph = objectFrom(
            """{
                "plan_id":"sample","version":4,"status":"DRAFT","title":"按时上课","date":"2026-12-05",
                "nodes":[{"id":"origin","name":"宿舍","kind":"origin"},{"id":"stop","name":"三教"}],
                "edges":[{"id":"second","from":"stop"},{"id":"first","from":"origin"}]
            }""",
        )
        val plan = HomePlan.from(graph, json)
        val request = requireNotNull(plan.rainRequest(450, 30))
        assertEquals(graph, request["plan"])
        assertEquals("450", request["depart_min"].toString())
        assertEquals(objectFrom("""{"kind":"route_delay","data":{"edge_id":"first","delay_min":30}}"""), request["trigger"])
        assertEquals("440", plan.rainRequest(440, 30)?.get("depart_min").toString())
    }

    @Test
    fun `changing departure invalidates both simulations but changing delay only invalidates rain`() {
        val inspection = PlanInspection(probability = 1.0, departBy = "07:43")
        val rain = RainComparison(1, inspection, inspection, emptyList(), emptyList())
        val checked = HomeState(inspection = inspection, rain = rain, saved = true)
        val later = checked.withDeparture(450)
        assertEquals(450, later.departureMinute)
        assertNull(later.inspection)
        assertNull(later.rain)
        assertEquals(true, later.saved)
        val delayed = checked.withRainDelay(30)
        assertEquals(30, delayed.rainDelayMinutes)
        assertEquals(inspection, delayed.inspection)
        assertNull(delayed.rain)
        val closed = delayed.withPlan(null)
        assertEquals(HomeState(), closed)
    }

    @Test
    fun `rain comparison retains arrival impact when no acceptable option exists`() {
        val response = objectFrom(
            """{
                "base_version":1,"before":{"p_all":1.0},"after":{"p_all":0.4},
                "affected":[{"node":"n1","before":{"arrive_p90":438.5},"after":{"arrive_p90":461.2}}],
                "options":[]
            }""",
        )
        val comparison = json.decodeFromJsonElement<RainComparison>(response)
        assertEquals(1, comparison.baseVersion)
        assertEquals(0.4, comparison.after.probability, 0.0)
        val impact = comparison.affected.single()
        assertEquals("n1", impact.node)
        assertEquals(438.5, requireNotNull(impact.before.arrivalP90), 0.0)
        assertEquals(461.2, requireNotNull(impact.after.arrivalP90), 0.0)
        assertEquals(emptyList<Any>(), comparison.options)
    }

    @Test
    fun `inspection retains evidence and renders null and cross-day arrivals`() {
        val inspection = PlanInspection.from(
            objectFrom("""{
                "sim":{"p_all":0.0,"depart_by":null,"weakest":null,"per_node":[
                    {"node":"n1","arrive_p90":1480.5,"slack_p50":-6},
                    {"node":"n2","arrive_p90":null,"slack_p50":null},
                    {"node":"n3","arrive_p90":"07:52"}
                ]},
                "evidence":{"labels":[{"field":"e1.eta_min","tag":"amap_route"}]}
            }"""),
            json,
        )
        assertNull(inspection.departBy)
        assertEquals("n1", inspection.perNode[0].node)
        assertEquals(-6.0, requireNotNull(inspection.perNode[0].slackP50), 0.0)
        assertEquals("第 2 天 00:41", formatPlanArrival(inspection.perNode[0].arrivalP90))
        assertEquals("未知", formatPlanArrival(inspection.perNode[1].arrivalP90))
        assertNull(inspection.perNode[1].slackP50)
        assertEquals("07:52", formatPlanArrival(inspection.perNode[2].arrivalP90))
        assertEquals("amap_route", inspection.sources.single().tag)
    }

    @Test
    fun `a null replan arrival still shows the comparison`() {
        val result = json.decodeFromJsonElement<RainComparison>(objectFrom("""{
            "base_version":1,"before":{"p_all":1.0},"after":{"p_all":0.0},
            "affected":[{"node":"n1","before":{"arrive_p90":"07:52"},"after":{"arrive_p90":null}}],
            "options":[]
        }"""))
        assertEquals("07:52", formatPlanArrival(result.affected.single().before.arrivalP90))
        assertNull(result.affected.single().after.arrivalP90)
    }

    @Test
    fun `a spoken destination is visible even when the server has no route`() {
        val old = HomePlan.from(objectFrom("""{"plan_id":"old","nodes":[],"edges":[]}"""), json)
        val inspection = PlanInspection(1.0)
        val previous = HomeState().withPlan(old, isSaved = true).copy(inspection = inspection)
        val parsed = json.decodeFromJsonElement<ParseResponse>(objectFrom("""{
            "draft_plan":null,
            "intent":{"origin":null,"must":[{"text":"我想去国家博物馆","keyword":"国家博物馆"}]},
            "questions":["请补充起点","几点出发？"]
        }"""))
        val updated = previous.withParseResponse(parsed, json)
        assertEquals("国家博物馆", updated.parseIntent?.activities?.single()?.label)
        assertNull(updated.notice)
        assertEquals(previous, updated.copy(parseIntent = null))
    }

    @Test
    fun `an activity without a named place still yields a goal instead of a fake draft`() {
        val parsed = json.decodeFromJsonElement<ParseResponse>(objectFrom("""{
            "draft_plan":null,"intent":{"must":[{"text":"和同学吃饭","keyword":null}]},
            "questions":["在哪儿吃？"]
        }"""))
        val result = HomeState().withParseResponse(parsed, json)
        assertEquals("和同学吃饭", result.parseIntent?.activities?.single()?.label)
        assertNull(result.plan)
        assertEquals(false, result.saved)
    }

    @Test
    fun `confirming a candidate requires the same graph version and result`() {
        val old = HomePlan.from(objectFrom("""{"plan_id":"same","version":1,"nodes":[],"edges":[]}"""), json)
        val result = json.decodeFromJsonElement<RainComparison>(objectFrom("""{
            "base_version":1,"before":{"p_all":1.0},"after":{"p_all":1.0},"affected":[],
            "options":[{"option_id":"keep_route","sim":{"p_all":1.0},"plan_after":{
                "plan_id":"same","version":2,"status":"REPLANNING","nodes":[],"edges":[],"future":{"preserved":true}
            }}]
        }"""))
        val state = HomeState().withPlan(old, isSaved = true).copy(rain = result)
        val candidate = requireNotNull(state.rainCandidate(old, result, "keep_route", json))
        assertEquals(2, candidate.summary.version)
        assertEquals("DRAFT", candidate.summary.status)
        assertEquals("DRAFT", candidate.toEntity(0, accountKey = "test-account").status)
        assertEquals(objectFrom("""{"preserved":true}"""), candidate.graph["future"])
        assertNull(state.rainCandidate(old, result.copy(), "keep_route", json))
        assertNull(state.withPlan(candidate, isSaved = true).rainCandidate(old, result, "keep_route", json))
        assertNull(state.copy(saved = false).rainCandidate(old, result, "keep_route", json))
    }

    private fun objectFrom(value: String): JsonObject = json.parseToJsonElement(value).jsonObject
}
