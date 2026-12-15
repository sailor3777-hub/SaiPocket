package io.saipocket.core

import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/** Current weather and a forecast from Open-Meteo: free, no key. Ported from SaiHarness core/weather.py. */
class Weather(
    private val geocodeUrl: String = "https://geocoding-api.open-meteo.com/v1/search",
    private val forecastUrl: String = "https://api.open-meteo.com/v1/forecast",
) {
    private val http = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).callTimeout(20, TimeUnit.SECONDS).build()

    private class Place(val latitude: Double, val longitude: Double, val label: String)

    fun report(location: String, days: Int, cancel: Cancellation): String {
        val place = find(location, cancel)
        val data = get(forecastUrl, mapOf(
            "latitude" to "${place.latitude}", "longitude" to "${place.longitude}", "timezone" to "auto",
            "forecast_days" to "${days.coerceIn(1, 16)}", "wind_speed_unit" to "ms",
            "current" to "temperature_2m,apparent_temperature,relative_humidity_2m,precipitation,weather_code,wind_speed_10m,wind_direction_10m,wind_gusts_10m",
            "daily" to "weather_code,temperature_2m_max,temperature_2m_min,precipitation_sum,precipitation_probability_max,wind_speed_10m_max",
        ), cancel)
        val out = StringBuilder("Weather for ${place.label}, time zone ${data.str("timezone") ?: "?"}")
        data.obj("current")?.let { c ->
            fun v(key: String) = c.str(key) ?: "?"
            out.append("\nNow (${v("time").replace('T', ' ')}): ${sky(c.int("weather_code"))}, ${v("temperature_2m")} °C (feels like ${v("apparent_temperature")} °C), ")
                .append("humidity ${v("relative_humidity_2m")}%, wind ${v("wind_speed_10m")} m/s from ${direction(c.int("wind_direction_10m"))}, ")
                .append("gusts ${v("wind_gusts_10m")} m/s, precipitation ${v("precipitation")} mm")
        }
        data.obj("daily")?.let { d ->
            val dates = d.arr("time").orEmpty()
            if (dates.isNotEmpty()) out.append("\nForecast by day:")
            for (i in dates.indices) {
                fun v(key: String) = d.arr(key)?.getOrNull(i).text()
                out.append("\n${v("time")}: ${sky(v("weather_code")?.toDoubleOrNull()?.toInt())}, ${v("temperature_2m_min") ?: "?"}..${v("temperature_2m_max") ?: "?"} °C, ")
                    .append("precipitation ${v("precipitation_sum") ?: "?"} mm").append(v("precipitation_probability_max")?.let { " ($it% chance)" }.orEmpty())
                    .append(", wind up to ${v("wind_speed_10m_max") ?: "?"} m/s")
            }
        }
        return out.append("\nSource: Open-Meteo.com").toString()
    }

    /** "City, Country" prefers that country among the matches. */
    private fun find(location: String, cancel: Cancellation): Place {
        COORDINATES.matchEntire(location)?.let { m ->
            val (lat, lon) = m.destructured
            if (lat.toDouble() !in -90.0..90.0 || lon.toDouble() !in -180.0..180.0) throw ToolError("coordinates out of range: $location")
            return Place(lat.toDouble(), lon.toDouble(), "$lat, $lon")
        }
        val name = location.substringBefore(',').trim()
        val hint = location.substringAfter(',', "").trim().lowercase()
        if (name.isEmpty()) throw ToolError("no place given: pass a city name or \"latitude, longitude\"")
        // the service matches names only in the language of the request
        val languages = if (name.any { it in 'Ѐ'..'ӿ' }) listOf("ru", "en") else listOf("en")
        val found = languages.firstNotNullOfOrNull { language ->
            get(geocodeUrl, mapOf("name" to name, "count" to "10", "language" to language, "format" to "json"), cancel).arr("results")
                ?.mapNotNull { it as? JsonObject }?.filter { it.number("latitude") != null && it.number("longitude") != null }?.ifEmpty { null }
        } ?: throw ToolError("the place \"$name\" was not found. Try another spelling, the English name or coordinates")
        val best = found.firstOrNull { r -> hint.isNotEmpty() && listOf("country", "country_code", "admin1", "admin2").any { hint in r.str(it).orEmpty().lowercase() } } ?: found.first()
        val lat = best.number("latitude")!!
        val lon = best.number("longitude")!!
        val label = listOfNotNull(best.str("name"), best.str("admin1"), best.str("country")).distinct().joinToString()
        return Place(lat, lon, label + String.format(Locale.ROOT, " (%.2f, %.2f)", lat, lon))
    }

    private fun JsonObject.number(key: String) = str(key)?.toDoubleOrNull()

    private fun get(url: String, parameters: Map<String, String>, cancel: Cancellation): JsonObject {
        val address = url.toHttpUrl().newBuilder().apply { parameters.forEach { (k, v) -> addQueryParameter(k, v) } }.build()
        val call = http.newCall(Request.Builder().url(address).header("User-Agent", "SaiPocket").build())
        val (code, body) = try {
            cancel.during({ call.cancel() }) { call.execute().use { it.code to it.body.string() } }
        } catch (e: IOException) {
            throw ToolError("Open-Meteo is unavailable: ${e.message}")
        }
        val data = parseObject(body)
        if (code !in 200..299 || data == null) throw ToolError("Open-Meteo error $code: ${data?.str("reason") ?: "invalid reply"}")
        return data
    }

    fun tool() = Tool("get_weather", "Current weather and a daily forecast, metric units. Use it for any question about weather, temperature, rain, snow or wind.", true, listOf(
        Param("location", "string", "City (\"Berlin\", \"Paris, France\") or \"latitude, longitude\". If the user did not say where, ask"),
        Param("days", "integer", "Days of forecast, 1 to 16, default 3", false))) { a, c -> report(a.text("location"), a.int("days", 3), c) }

    companion object {
        private val COORDINATES = Regex("""\s*(-?\d+(?:\.\d+)?)\s*[,; ]\s*(-?\d+(?:\.\d+)?)\s*""")
        private val WINDS = listOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")

        /** WMO weather interpretation codes. */
        private val SKY = mapOf(
            0 to "clear sky", 1 to "mainly clear", 2 to "partly cloudy", 3 to "overcast", 45 to "fog", 48 to "depositing rime fog",
            51 to "light drizzle", 53 to "drizzle", 55 to "dense drizzle", 56 to "light freezing drizzle", 57 to "freezing drizzle",
            61 to "light rain", 63 to "rain", 65 to "heavy rain", 66 to "light freezing rain", 67 to "freezing rain",
            71 to "light snow", 73 to "snow", 75 to "heavy snow", 77 to "snow grains",
            80 to "light rain showers", 81 to "rain showers", 82 to "violent rain showers", 85 to "light snow showers", 86 to "snow showers",
            95 to "thunderstorm", 96 to "thunderstorm with light hail", 99 to "thunderstorm with hail",
        )

        private fun sky(code: Int?) = if (code == null) "unknown" else SKY[code] ?: "weather code $code"
        internal fun direction(degrees: Int?) = if (degrees == null) "?" else WINDS[(degrees / 45.0).roundToInt().mod(8)]
    }
}
