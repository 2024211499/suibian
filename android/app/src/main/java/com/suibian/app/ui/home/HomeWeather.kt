package com.suibian.app.ui.home

import java.time.LocalDate
import java.time.OffsetDateTime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement

@Serializable
data class WeatherInspectionDetails(
    val status: String = "unavailable",
    @SerialName("bike_available") val bikeAvailable: Boolean? = null,
    @SerialName("blocked_edges") val blockedEdges: List<String> = emptyList(),
    val sources: Map<String, LegForecastSource> = emptyMap(),
)

@Serializable
data class LegForecastSource(val attributions: List<String> = emptyList())

data class WeatherInspection(val inspection: PlanInspection?, val weather: WeatherInspectionDetails) {
    companion object {
        fun from(response: JsonObject, json: Json): WeatherInspection {
            val details = (response["weather"] as? JsonObject)?.let {
                json.decodeFromJsonElement<WeatherInspectionDetails>(it)
            } ?: WeatherInspectionDetails()
            val result = if (details.status in listOf("applied", "blocked") &&
                response["sim"] != null && response["sim"] != JsonNull
            ) PlanInspection.from(response, json) else null
            return WeatherInspection(result, details)
        }
    }
}

internal fun isFutureWeatherDeparture(date: String?, departMin: Int, now: OffsetDateTime): Boolean {
    if (date == null || departMin !in 0..1439) return false
    return runCatching {
        LocalDate.parse(date).atStartOfDay().plusMinutes(departMin.toLong()).atOffset(now.offset).isAfter(now)
    }.getOrDefault(false)
}
