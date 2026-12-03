package fr.spirit.horizon.live;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONException;
import org.json.JSONObject;

/** Destinations enregistrées sur ce téléphone. */
final class SavedDestinations {
    private static final int LIMIT = 12;
    record Entry(String key, String shortcut, JSONObject place) {}
    private final SharedPreferences prefs;

    SavedDestinations(Context context) {
        prefs = context.getSharedPreferences("spirit_destinations", Context.MODE_PRIVATE);
    }

    List<Entry> entries() {
        List<Entry> result = new ArrayList<>();
        add(result, "home", "Maison");
        add(result, "work", "Travail");
        prefs.getAll().keySet().stream().filter(key -> key.startsWith("favorite:"))
            .sorted().forEach(key -> add(result, key, null));
        return result;
    }

    private void add(List<Entry> result, String key, String shortcut) {
        String value = prefs.getString(key, null);
        if (value == null) return;
        try {
            result.add(new Entry(key, shortcut, new JSONObject(value)));
        } catch (JSONException invalid) {
            // Une entrée ancienne illisible ne bloque pas la recherche.
        }
    }

    private String keyOf(JSONObject place) {
        return "favorite:" + place.optJSONArray("coordinates");
    }

    boolean isFavorite(JSONObject place) { return prefs.contains(keyOf(place)); }

    void remove(String key) { prefs.edit().remove(key).apply(); }

    boolean toggleFavorite(JSONObject place) {
        String key = keyOf(place);
        if (prefs.contains(key)) {
            remove(key);
            return true;
        }
        if (prefs.getAll().keySet().stream().filter(k -> k.startsWith("favorite:")).count() >= LIMIT) return false;
        save(key, place);
        return true;
    }

    void save(String key, JSONObject place) { prefs.edit().putString(key, place.toString()).apply(); }
}
