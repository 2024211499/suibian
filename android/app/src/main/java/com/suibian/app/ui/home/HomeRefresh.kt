package com.suibian.app.ui.home

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement

@Serializable
data class RefreshWeather(
    val status: String = "unavailable",
    @SerialName("hourly_precip_mm") val hourlyPrecipitation: Double? = null,
    @SerialName("precip_from") val precipFrom: String? = null,
    @SerialName("bike_available") val bikeAvailable: Boolean? = null,
    val attributions: List<String> = emptyList(),
    val warnings: List<ForecastWarning> = emptyList(),
)

@Serializable
data class ForecastWarning(val title: String? = null)

@Serializable
data class RefreshError(val field: String, val code: String)

data class RouteRefreshDetails(
    val changed: List<String>,
    val unrefreshedEdges: List<String>,
    val weather: RefreshWeather,
    val errors: List<RefreshError>,
)

data class RouteRefresh(val plan: HomePlan, val details: RouteRefreshDetails) {
    companion object {
        fun from(response: JsonObject, original: HomePlan, json: Json): RouteRefresh {
            val payload = json.decodeFromJsonElement<RefreshResponse>(response)
            val patches = payload.planPatch.edges.groupBy { (it["id"] as? JsonPrimitive)?.content }
            val updatedIds = mutableSetOf<String>()
            val originalEdges = original.graph.getValue("edges") as JsonArray
            val updatedEdges = originalEdges.zip(original.summary.edges) { value, leg ->
                val patch = patches[leg.id]?.singleOrNull()
                if (patch == null) value else {
                    updatedIds.add(leg.id)
                    JsonObject((value as JsonObject) + patch.filterKeys { it !in identityFields })
                }
            }
            val updatedPlan = HomePlan.from(JsonObject(original.graph + ("edges" to JsonArray(updatedEdges))), json)
            return RouteRefresh(updatedPlan, RouteRefreshDetails(
                changed = payload.changed.filter { it in updatedIds }.distinct(),
                unrefreshedEdges = original.summary.edges.map { it.id }.filterNot { it in updatedIds },
                weather = payload.weather,
                errors = payload.errors,
            ))
        }

        private val identityFields = setOf("id", "from", "to", "mode")
    }
}

@Serializable
private data class RefreshResponse(
    @SerialName("plan_patch") val planPatch: EdgePatches,
    val changed: List<String> = emptyList(),
    val weather: RefreshWeather = RefreshWeather(),
    val errors: List<RefreshError> = emptyList(),
)

@Serializable
private data class EdgePatches(val edges: List<JsonObject> = emptyList())
