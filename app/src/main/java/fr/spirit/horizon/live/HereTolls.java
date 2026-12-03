package fr.spirit.horizon.live;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.NumberFormat;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

final class HereTolls {
    private static final String BASE = "https://router.hereapi.com/v8/";
    private static final String UNAVAILABLE = "Tarif péages indisponible";

    private HereTolls() {}

    static String estimate(String plan, String key) {
        try {
            JSONArray route = new JSONObject(plan).getJSONArray("route");
            JSONArray trace = new JSONArray();
            for (int i = 0; i < route.length(); i++) {
                JSONArray point = route.getJSONArray(i);
                trace.put(new JSONObject().put("lat", point.getDouble(1)).put("lng", point.getDouble(0)));
            }
            if (trace.length() < 2) return UNAVAILABLE;
            String credentials = "&apiKey=" + encode(key);
            String handle = firstRoute(request("import?transportMode=car&return=routeHandle" + credentials,
                new JSONObject().put("trace", trace).toString())).getString("routeHandle");
            return label(firstRoute(request("routes/" + encode(handle) +
                "?transportMode=car&return=polyline,summary,tolls&spans=tollSystems&currency=EUR" +
                "&tolls%5Bsummaries%5D=total" + credentials, null)));
        } catch (Exception failure) {
            // Le message réseau peut inclure l'URL signée.
            return UNAVAILABLE;
        }
    }

    private static String label(JSONObject route) throws Exception {
        JSONArray sections = route.getJSONArray("sections");
        if (sections.length() == 0) return UNAVAILABLE;
        double total = 0;
        boolean incomplete = false;
        boolean priced = false;
        for (int i = 0; i < sections.length(); i++) {
            JSONObject section = sections.getJSONObject(i);
            JSONArray notices = section.optJSONArray("notices");
            if (notices != null) for (int n = 0; n < notices.length(); n++) {
                String code = notices.getJSONObject(n).optString("code");
                if (code.equals("tollsDataUnavailable") || code.startsWith("violated")) incomplete = true;
            }
            JSONObject summary = section.getJSONObject("summary").optJSONObject("tolls");
            JSONObject price = summary == null ? null : summary.optJSONObject("total");
            if (price != null && "EUR".equals(price.optString("currency")) &&
                    Double.isFinite(price.optDouble("value")) && price.optDouble("value") >= 0) {
                total += price.getDouble("value");
                priced = true;
            } else {
                JSONArray tolls = section.optJSONArray("tolls");
                if (tolls != null && tolls.length() > 0) incomplete = true;
            }
        }
        if (incomplete && !priced) return UNAVAILABLE;
        String amount = NumberFormat.getCurrencyInstance(Locale.FRANCE).format(total);
        return incomplete ? "Péages · tarif incomplet (" + amount + ")" : "Péages estimés · " + amount;
    }

    private static JSONObject firstRoute(JSONObject data) throws Exception {
        return data.getJSONArray("routes").getJSONObject(0);
    }

    private static String encode(String part) throws IOException {
        return URLEncoder.encode(part, "UTF-8");
    }

    private static JSONObject request(String path, String body) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(BASE + path).openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(4000);
        connection.setReadTimeout(6000);
        try {
            if (body != null) {
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json");
                connection.setFixedLengthStreamingMode(bytes.length);
                try (var output = connection.getOutputStream()) { output.write(bytes); }
            }
            if (connection.getResponseCode() != 200) throw new IOException("HERE");
            try (var input = connection.getInputStream(); var output = new ByteArrayOutputStream()) {
                byte[] chunk = new byte[8192];
                int read;
                while ((read = input.read(chunk)) != -1) output.write(chunk, 0, read);
                return new JSONObject(output.toString("UTF-8"));
            }
        } finally {
            connection.disconnect();
        }
    }
}
