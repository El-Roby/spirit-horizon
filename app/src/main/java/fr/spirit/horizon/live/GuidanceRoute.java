package fr.spirit.horizon.live;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

record GuidanceRoute(List<Segment> segments, List<Turn> turns, JSONArray geometry, double length,
        List<Timing> timing) {
    record Point(double longitude, double latitude) {
        static Point read(JSONArray coordinates) throws Exception {
            return new Point(coordinates.getDouble(0), coordinates.getDouble(1));
        }
    }
    record Segment(Point from, Point to, double start, double length) {}
    /** Manœuvre : position, consigne, et détails OSRM utiles au bandeau (sortie, directions, voies). */
    record Turn(double at, String text, String type, String modifier, String exit, String ref,
            String destinations, JSONArray lanes) {
        /** Manœuvre d'échangeur ou de voie rapide : annonces longues et carte de virage agrandie plus tôt. */
        boolean major() {
            return switch (type) {
                case "off ramp", "on ramp", "fork", "merge" -> true;
                default -> !destinations.isBlank() || (lanes != null && lanes.length() > 2);
            };
        }
    }
    /** Durée OSRM d'une étape, pour l'heure d'arrivée. */
    record Timing(double start, double length, double duration) {}
    record Match(double along, double gap) {}

    static GuidanceRoute load(Point from, CarStation target) throws Exception {
        URI address = URI.create("https://routing.openstreetmap.de/routed-car/route/v1/driving/" +
            from.longitude() + "," + from.latitude() + ";" + target.longitude() + "," + target.latitude() +
            "?steps=true&overview=false&geometries=geojson");
        HttpURLConnection connection = (HttpURLConnection) address.toURL().openConnection();
        connection.setRequestProperty("User-Agent", "SpiritHorizon/0.34 Android navigation");
        connection.setRequestProperty("Accept", "application/json");
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(12000);
        try (InputStream input = connection.getInputStream()) {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int length; (length = input.read(buffer)) != -1;) {
                if (body.size() + length > 4_000_000) throw new IOException("Réponse routière trop grande");
                body.write(buffer, 0, length);
            }
            return parse(new JSONObject(new String(body.toByteArray(), StandardCharsets.UTF_8)));
        } finally {
            connection.disconnect();
        }
    }

    static GuidanceRoute parse(JSONObject document) throws Exception {
        return parseSteps(document.getJSONArray("routes").getJSONObject(0)
            .getJSONArray("legs").getJSONObject(0).getJSONArray("steps"));
    }

    static GuidanceRoute parseSteps(JSONArray steps) throws Exception {
        List<Segment> segments = new ArrayList<>();
        List<Turn> turns = new ArrayList<>();
        List<Timing> timing = new ArrayList<>();
        JSONArray geometry = new JSONArray();
        double distance = 0;
        for (int index = 0; index < steps.length(); index++) {
            JSONObject step = steps.getJSONObject(index);
            JSONObject maneuver = step.getJSONObject("maneuver");
            if (!"depart".equals(maneuver.optString("type"))) {
                turns.add(new Turn(distance, instruction(maneuver, step.optString("name"), step.optString("ref")),
                    maneuver.optString("type"), maneuver.optString("modifier"), step.optString("exits"),
                    step.optString("ref"), step.optString("destinations"), lanesOf(step)));
            }
            double stepStart = distance;
            JSONArray coordinates = step.getJSONObject("geometry").getJSONArray("coordinates");
            Point previous = null;
            for (int i = 0; i < coordinates.length(); i++) {
                JSONArray coordinate = coordinates.getJSONArray(i);
                Point point = Point.read(coordinate);
                if (previous != null) {
                    double length = meters(previous, point);
                    if (length > 0) {
                        segments.add(new Segment(previous, point, distance, length));
                        distance += length;
                    }
                }
                geometry.put(coordinate);
                previous = point;
            }
            timing.add(new Timing(stepStart, distance - stepStart, Math.max(0, step.optDouble("duration", 0))));
        }
        if (segments.isEmpty()) throw new IllegalArgumentException("Trajet vide");
        return new GuidanceRoute(List.copyOf(segments), List.copyOf(turns), geometry, distance, List.copyOf(timing));
    }

    Match match(Point point, double progress) {
        double best = Double.POSITIVE_INFINITY;
        double along = progress;
        double scale = 111320 * Math.cos(Math.toRadians(point.latitude));
        for (Segment segment : segments) {
            if (segment.start + segment.length < progress - 60) continue;
            double x = (segment.from.longitude - point.longitude) * scale;
            double y = (segment.from.latitude - point.latitude) * 111320;
            double dx = (segment.to.longitude - segment.from.longitude) * scale;
            double dy = (segment.to.latitude - segment.from.latitude) * 111320;
            double fraction = Math.max(0, Math.min(1, -(x * dx + y * dy) / (dx * dx + dy * dy)));
            double gap = Math.hypot(x + fraction * dx, y + fraction * dy);
            double candidate = segment.start + segment.length * fraction;
            double score = gap + Math.max(0, candidate - progress - 300) * 0.035;
            if (score < best) {
                best = score;
                along = candidate;
            }
        }
        return new Match(along, best - Math.max(0, along - progress - 300) * 0.035);
    }

    /** Secondes restantes selon les durées OSRM, au prorata dans l'étape en cours. */
    double remainingSeconds(double progress) {
        double seconds = 0;
        for (Timing step : timing) {
            double end = step.start() + step.length();
            if (end <= progress) continue;
            double share = step.length() <= 0 ? 1 : Math.min(1, (end - Math.max(progress, step.start())) / step.length());
            seconds += step.duration() * share;
        }
        return seconds;
    }

    /** Voies à la manœuvre (OSRM intersections[0].lanes) : [{"indications":[…],"valid":bool}], ou null. */
    private static JSONArray lanesOf(JSONObject step) {
        JSONArray intersections = step.optJSONArray("intersections");
        if (intersections == null || intersections.length() == 0) return null;
        JSONArray lanes = intersections.optJSONObject(0) == null ? null :
            intersections.optJSONObject(0).optJSONArray("lanes");
        return lanes == null || lanes.length() < 2 ? null : lanes;
    }

    static double meters(Point a, Point b) {
        return 111320 * Math.hypot((a.longitude - b.longitude) *
            Math.cos(Math.toRadians((a.latitude + b.latitude) / 2)), a.latitude - b.latitude);
    }

    private static String instruction(JSONObject maneuver, String name, String ref) {
        String road = name.isBlank() ? ref : name;
        String suffix = road.isBlank() ? "" : " vers " + road;
        String modifier = maneuver.optString("modifier");
        String side = modifier.contains("left") ? "gauche" : modifier.contains("right") ? "droite" : "";
        return switch (maneuver.optString("type")) {
            case "arrive" -> "Vous arrivez";
            case "roundabout", "rotary", "roundabout turn" -> {
                int exit = maneuver.optInt("exit");
                yield exit > 0 ? "Au rond-point, prenez la sortie " + exit + suffix : "Entrez dans le rond-point";
            }
            case "exit roundabout", "exit rotary" -> "Sortez du rond-point" + suffix;
            case "off ramp" -> "Prenez la sortie" + (side.isEmpty() ? "" : " à " + side) + suffix;
            case "on ramp" -> "Prenez la bretelle" + suffix;
            case "fork", "keep" -> side.isEmpty() ? "Continuez" + suffix : "Restez à " + side + suffix;
            case "merge" -> "Insérez-vous" + suffix;
            default -> {
                if ("uturn".equals(modifier)) yield "Faites demi-tour";
                if (side.isEmpty()) yield "Continuez tout droit" + suffix;
                if (modifier.startsWith("slight")) yield "Obliquez à " + side + suffix;
                yield "Tournez à " + side + suffix;
            }
        };
    }
}
