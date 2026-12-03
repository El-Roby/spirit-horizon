package fr.spirit.horizon.live;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

final class TrafficDetour {
    record Offer(int delaySeconds, int savedSeconds, double energy, GuidanceRoute route) {}
    private TrafficDetour() {}

    static Offer check(GuidanceRoute current, double progress, GuidanceRoute.Point fix, String key) throws Exception {
        JSONArray trace = new JSONArray();
        GuidanceRoute.Segment first = current.segments().stream()
            .filter(segment -> segment.start() + segment.length() > progress).findFirst().orElseThrow();
        double fraction = Math.max(0, (progress - first.start()) / first.length());
        var origin = new GuidanceRoute.Point(
            first.from().longitude() + (first.to().longitude() - first.from().longitude()) * fraction,
            first.from().latitude() + (first.to().latitude() - first.from().latitude()) * fraction);
        if (GuidanceRoute.meters(origin, fix) > 65) return null;
        trace.put(coordinate(origin));
        for (var segment : current.segments()) {
            if (segment.start() + segment.length() > progress) trace.put(coordinate(segment.to()));
        }
        var end = current.segments().get(current.segments().size() - 1).to();
        var url = new URL("https://api.tomtom.com/routing/1/calculateRoute/" + origin.latitude() + "," +
            origin.longitude() + ":" + end.latitude() + "," + end.longitude() + "/json?key=" +
            java.net.URLEncoder.encode(key, "UTF-8") +
            "&traffic=true&maxAlternatives=1&alternativeType=betterRoute&minDeviationDistance=1400" +
            "&instructionsType=text&language=fr-FR&routeRepresentation=polyline" +
            "&vehicleEngineType=electric&constantSpeedConsumptionInkWhPerHundredkm=30,13:50,14:80,17:100,20:120,24:130,27");
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(8000);
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "application/json");
        try {
            try (var out = connection.getOutputStream()) {
                out.write(new JSONObject().put("supportingPoints", trace).toString().getBytes(StandardCharsets.UTF_8));
            }
            try (var in = connection.getInputStream(); var body = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                for (int count; (count = in.read(buffer)) != -1;) {
                    if (body.size() + count > 8_000_000) throw new IOException("Réponse trafic trop grande");
                    body.write(buffer, 0, count);
                }
                return offer(new JSONObject(body.toString("UTF-8")).getJSONArray("routes"));
            }
        } finally {
            connection.disconnect();
        }
    }

    static Offer offer(JSONArray routes) throws Exception {
        JSONObject reference = routes.getJSONObject(0).getJSONObject("summary");
        int delay = reference.optInt("trafficDelayInSeconds");
        if (delay < 300) return null;
        if (routes.length() > 1) {
            JSONObject alternate = routes.getJSONObject(1);
            JSONObject summary = alternate.getJSONObject("summary");
            int duration = summary.optInt("travelTimeInSeconds", -1);
            int gain = reference.optInt("travelTimeInSeconds") - duration;
            double energy = summary.optDouble("batteryConsumptionInkWh");
            if (duration > 0 && gain >= 180 && Double.isFinite(energy) && energy >= 0) {
                try { return new Offer(delay, gain, energy, guidance(alternate, summary)); }
                catch (org.json.JSONException invalidGuidance) { /* L'alerte reste disponible. */ }
            }
        }
        return new Offer(delay, 0, 0, null);
    }

    static boolean enoughBattery(Offer offer, Float percent, boolean chargingStop) {
        return offer != null && offer.route() != null && percent != null && Float.isFinite(percent) &&
            percent - offer.energy() / 70 * 100 >= (chargingStop ? 15 : 30);
    }

    private static JSONObject coordinate(GuidanceRoute.Point point) throws Exception {
        return new JSONObject().put("latitude", point.latitude()).put("longitude", point.longitude());
    }

    private static GuidanceRoute guidance(JSONObject route, JSONObject summary) throws Exception {
        JSONArray points = route.getJSONArray("legs").getJSONObject(0).getJSONArray("points");
        JSONArray geometry = new JSONArray();
        List<GuidanceRoute.Segment> segments = new ArrayList<>();
        double length = 0;
        GuidanceRoute.Point previous = null;
        for (int i = 0; i < points.length(); i++) {
            JSONObject point = points.getJSONObject(i);
            var coordinate = new GuidanceRoute.Point(point.getDouble("longitude"), point.getDouble("latitude"));
            geometry.put(new JSONArray(List.of(coordinate.longitude(), coordinate.latitude())));
            if (previous != null) {
                double distance = GuidanceRoute.meters(previous, coordinate);
                if (distance > 0) {
                    segments.add(new GuidanceRoute.Segment(previous, coordinate, length, distance));
                    length += distance;
                }
            }
            previous = coordinate;
        }
        if (segments.isEmpty()) throw new org.json.JSONException("Tracé vide");
        JSONArray instructions = route.getJSONObject("guidance").getJSONArray("instructions");
        List<GuidanceRoute.Turn> turns = new ArrayList<>();
        double scale = length / Math.max(1, summary.getDouble("lengthInMeters"));
        for (int i = 0; i < instructions.length(); i++) {
            JSONObject instruction = instructions.getJSONObject(i);
            String text = instruction.optString("message").strip().replaceFirst("[.!]$", "");
            String maneuver = instruction.optString("maneuver");
            if (text.isBlank() || "DEPART".equals(maneuver)) continue;
            String type = maneuver.contains("EXIT") ? "off ramp" :
                maneuver.contains("ARRIVE") ? "arrive" : "turn";
            String modifier = maneuver.contains("LEFT") ? "left" : maneuver.contains("RIGHT") ? "right" : "straight";
            turns.add(new GuidanceRoute.Turn(Math.min(length, instruction.getDouble("routeOffsetInMeters") * scale),
                text, type, modifier, instruction.optString("exitNumber"), "", "", null));
        }
        if (turns.isEmpty()) throw new org.json.JSONException("Consignes absentes");
        return new GuidanceRoute(List.copyOf(segments), List.copyOf(turns), geometry, length,
            List.of(new GuidanceRoute.Timing(0, length, summary.getDouble("travelTimeInSeconds"))));
    }
}
