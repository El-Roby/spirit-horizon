package net.prototux.aare.car

import android.content.Context
import android.location.Location
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/**
 * AARE Spirit — borne rapide la plus proche (tuile « Prochaine étape » sans trajet).
 * Sources identiques à Spirit Horizon : OFEN (CH), DGT (ES), PUN (IT) embarqués dans les assets,
 * ODRÉ / IRVE (FR) interrogé autour de la position. Disponibilité : OFEN (CH) et IRVE dynamique (FR),
 * affichée seulement si le statut est récent (sinon « inconnue »).
 */
object SpiritNearby {
    private const val TAG = "SpiritNearby"
    private const val MIN_KW = 100.0
    private const val MAX_KM = 60.0

    data class Charger(
        val name: String,
        val operator: String,
        val powerKw: Int,
        val km: Double,
        val country: String,
        val latitude: Double,
        val longitude: Double,
        val free: Int? = null,
        val total: Int? = null,
    )

    private data class Station(val lon: Double, val lat: Double, val name: String, val operator: String,
        val power: Double, val country: String, val chargePointIds: List<String> = emptyList(), val stationId: String? = null)

    @Volatile private var bundled: List<Station>? = null

    /** Blocking: call off the main thread. */
    fun nearest(context: Context, where: Location): Charger? = nearestList(context, where, 1).firstOrNull()

    /** Les [limit] bornes rapides les plus proches (≤ 60 km), avec leur disponibilité si connue. Bloquant. */
    fun nearestList(context: Context, where: Location, limit: Int = 3): List<Charger> = runCatching {
        val candidates = (bundled(context).filter { nearBox(it, where) } + french(where))
            .map { it to km(where, it) }.filter { it.second <= MAX_KM }.sortedBy { it.second }
            // une seule ligne par lieu (plusieurs opérateurs déclarent parfois la même station)
            .distinctBy { (s, _) -> String.format(Locale.ROOT, "%.3f,%.3f", s.lon, s.lat) }
            .take(limit)
        val swissIds = candidates.filter { it.first.country == "CH" }.flatMap { it.first.chargePointIds }
        val swissStatuses = if (swissIds.isEmpty()) emptyMap() else runCatching { swissStatuses(swissIds.toSet()) }.getOrDefault(emptyMap())
        candidates.map { (s, d) ->
            val (free, total) = runCatching {
                when (s.country) {
                    "CH" -> if (s.chargePointIds.isEmpty() || swissStatuses.isEmpty()) null to null else count(s.chargePointIds, swissStatuses)
                    "FR" -> s.stationId?.let(::frenchStatus) ?: (null to null)
                    else -> null to null
                }
            }.getOrDefault(null to null)
            Charger(s.name, s.operator, Math.round(s.power).toInt(), d, s.country, s.lat, s.lon, free, total)
        }
    }.onFailure { Log.i(TAG, "nearest: ${it.message}") }.getOrDefault(emptyList())

    private fun nearBox(s: Station, w: Location) = Math.abs(s.lat - w.latitude) < 0.6 && Math.abs(s.lon - w.longitude) < 0.9

    private fun km(w: Location, s: Station): Double {
        val rad = Math.PI / 180
        val dx = (s.lon - w.longitude) * rad * Math.cos((s.lat + w.latitude) / 2 * rad)
        val dy = (s.lat - w.latitude) * rad
        return Math.hypot(dx, dy) * 6371.0
    }

    private fun bundled(context: Context): List<Station> = bundled ?: synchronized(this) {
        bundled ?: listOf("bfe-ccs.json", "dgt-ccs.json", "pun-ccs.json").flatMap { file ->
            runCatching {
                val json = JSONObject(context.assets.open(file).bufferedReader().use { it.readText() })
                val list = json.getJSONArray("stations")
                (0 until list.length()).mapNotNull { i ->
                    val o = list.getJSONObject(i)
                    val p = o.optJSONArray("point") ?: return@mapNotNull null
                    val power = o.optDouble("power", 0.0)
                    if (o.optString("plug") != "CCS" || power < MIN_KW) return@mapNotNull null
                    val ids = o.optJSONArray("chargePointIds")?.let { a -> (0 until a.length()).map(a::getString) }.orEmpty()
                    Station(p.getDouble(0), p.getDouble(1), o.optString("name"), o.optString("operator"),
                        power, o.optString("country"), ids)
                }
            }.onFailure { Log.i(TAG, "$file: ${it.message}") }.getOrDefault(emptyList())
        }.also { bundled = it }
    }

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 7_000
        c.readTimeout = 7_000
        try { return c.inputStream.bufferedReader().use { it.readText() } } finally { c.disconnect() }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private const val GROUP = "nom_station,consolidated_longitude,consolidated_latitude,nom_enseigne,nom_operateur,id_station_itinerance"

    /** Bornes françaises ≥ 100 kW, CCS, accès libre, dans un carré d'environ 40 km. */
    private fun french(w: Location): List<Station> = runCatching {
        if (w.latitude < 41 || w.latitude > 51.5 || w.longitude < -5.5 || w.longitude > 10) return@runCatching emptyList()
        val dLat = 0.3
        val dLon = 0.3 / Math.max(0.4, Math.cos(Math.toRadians(w.latitude)))
        val f = { v: Double -> String.format(Locale.ROOT, "%.5f", v) }
        val where = "condition_acces = 'Accès libre' AND puissance_nominale >= ${MIN_KW.toInt()} AND " +
            "(prise_type_combo_ccs = 'true' OR prise_type_combo_ccs = 'TRUE' OR prise_type_combo_ccs = 'True') AND " +
            "consolidated_latitude >= ${f(w.latitude - dLat)} AND consolidated_latitude <= ${f(w.latitude + dLat)} AND " +
            "consolidated_longitude >= ${f(w.longitude - dLon)} AND consolidated_longitude <= ${f(w.longitude + dLon)}"
        val url = "https://odre.opendatasoft.com/api/explore/v2.1/catalog/datasets/bornes-irve/records" +
            // Une ligne par station (et non par point de charge) : sinon la limite de 100 coupe la liste.
            "?select=" + enc("$GROUP,max(puissance_nominale) as puissance_nominale") +
            "&group_by=" + enc(GROUP) + "&where=" + enc(where) + "&limit=100"
        val results = JSONObject(get(url)).optJSONArray("results") ?: JSONArray()
        (0 until results.length()).mapNotNull { i ->
            val o = results.getJSONObject(i)
            val lon = o.optDouble("consolidated_longitude", Double.NaN)
            val lat = o.optDouble("consolidated_latitude", Double.NaN)
            if (lon.isNaN() || lat.isNaN()) return@mapNotNull null
            Station(lon, lat, o.optString("nom_station"), o.optString("nom_enseigne").ifBlank { o.optString("nom_operateur") },
                o.optDouble("puissance_nominale", 0.0), "FR", stationId = o.optString("id_station_itinerance").ifBlank { null })
        }.distinctBy { String.format(Locale.ROOT, "%.4f,%.4f", it.lon, it.lat) }
    }.onFailure { Log.i(TAG, "IRVE: ${it.message}") }.getOrDefault(emptyList())

    private val KNOWN = setOf("Available", "Occupied", "Reserved", "OutOfService", "Inoperative")

    private fun count(ids: List<String>, statuses: Map<String, String>): Pair<Int?, Int?> {
        val values = ids.distinct().map { statuses[it] }
        if (values.isEmpty() || values.any { it == null || it !in KNOWN }) return null to null
        return values.count { it == "Available" } to values.size
    }

    /** OFEN : fichier national ; vide s'il a plus de 3 minutes. Statuts des [wanted] seulement. */
    private fun swissStatuses(wanted: Set<String>): Map<String, String> {
        val c = URL("https://data.geo.admin.ch/ch.bfe.ladestellen-elektromobilitaet/status/ch.bfe.ladestellen-elektromobilitaet.json")
            .openConnection() as HttpURLConnection
        c.connectTimeout = 7_000
        c.readTimeout = 10_000
        try {
            val age = System.currentTimeMillis() - c.lastModified
            if (c.lastModified <= 0 || age > 180_000 || age < -60_000) return emptyMap()
            val body = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            val statuses = HashMap<String, String>()
            val groups = body.getJSONArray("EVSEStatuses")
            for (g in 0 until groups.length()) {
                val records = groups.getJSONObject(g).getJSONArray("EVSEStatusRecord")
                for (r in 0 until records.length()) {
                    val rec = records.getJSONObject(r)
                    val id = rec.optString("EvseID")
                    if (id in wanted) statuses[id] = rec.optString("EVSEStatus")
                }
            }
            return statuses
        } finally { c.disconnect() }
    }

    /** IRVE dynamique : points de charge de la station, statut de moins de 5 minutes. */
    private fun frenchStatus(stationId: String): Pair<Int?, Int?> {
        if (!Regex("^[a-zA-Z0-9*_-]{3,80}$").matches(stationId)) return null to null
        val catalogue = JSONObject(get("https://odre.opendatasoft.com/api/explore/v2.1/catalog/datasets/bornes-irve/records" +
            "?select=" + enc("id_pdc_itinerance") +
            "&where=" + enc("id_station_itinerance = '$stationId' AND (prise_type_combo_ccs = 'true' OR prise_type_combo_ccs = 'TRUE' OR prise_type_combo_ccs = 'True')") +
            "&limit=100")).optJSONArray("results") ?: return null to null
        val ids = (0 until catalogue.length()).map { catalogue.getJSONObject(it).optString("id_pdc_itinerance") }.filter { it.isNotBlank() }.distinct()
        if (ids.isEmpty()) return null to null
        val data = JSONObject(get("https://tabular-api.data.gouv.fr/api/resources/89185b1f-f958-4c5b-9282-399a66ecee97/data/" +
            "?id_pdc_itinerance__in=" + enc(ids.joinToString(",")) + "&page_size=100")).optJSONArray("data") ?: return null to null
        val statuses = HashMap<String, String>()
        val stamps = HashMap<String, Long>()
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.ROOT)
        for (i in 0 until data.length()) {
            val row = data.getJSONObject(i)
            val t = runCatching { fmt.parse(row.optString("horodatage").replace(Regex("\\.\\d+"), ""))?.time }.getOrNull() ?: continue
            val age = System.currentTimeMillis() - t
            if (age > 300_000 || age < -60_000) continue
            val id = row.optString("id_pdc_itinerance")
            if ((stamps[id] ?: 0L) >= t) continue
            stamps[id] = t
            statuses[id] = when {
                row.optString("etat_pdc") == "hors_service" || row.optString("etat_prise_type_combo_ccs") == "hors_service" -> "OutOfService"
                row.optString("etat_pdc") == "en_service" && row.optString("etat_prise_type_combo_ccs") == "fonctionnel" ->
                    mapOf("libre" to "Available", "occupe" to "Occupied", "reserve" to "Reserved")[row.optString("occupation_pdc")] ?: "Unknown"
                else -> "Unknown"
            }
        }
        return count(ids, statuses)
    }
}
