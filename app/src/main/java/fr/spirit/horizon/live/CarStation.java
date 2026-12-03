package fr.spirit.horizon.live;

import android.os.SystemClock;
import org.json.JSONException;
import org.json.JSONObject;

record CarStation(String name, double latitude, double longitude, int kilometers, int arrival,
                  boolean reachable, boolean live) {
    // Shared only inside the application process. No trip coordinates are written to disk.
    record VehicleBattery(float percent, long measuredAt) {}
    static VehicleBattery vehicleBattery;

    static VehicleBattery recentVehicleBattery() {
        VehicleBattery reading = vehicleBattery;
        if (reading == null) return null;
        long age = System.currentTimeMillis() - reading.measuredAt();
        return age >= -5000 && age <= 18000 ? reading : null;
    }

    private static CarStation selected;
    private static long updatedAt;
    private static double batteryPercent;
    private static long batteryElapsed = -1;

    static void updateBattery(double percent, long measuredAt) {
        if (!Double.isFinite(percent) || percent < 0 || percent > 100) return;
        batteryPercent = percent;
        batteryElapsed = measuredAt;
    }

    static void clearBattery() { batteryElapsed = -1; }

    static String batteryForMap() {
        long age = SystemClock.elapsedRealtime() - batteryElapsed;
        return batteryElapsed >= 0 && age >= 0 && age <= 18000 ?
            Double.toString(batteryPercent) : "null";
    }
    private static String mapPlan = "null";

    static String mapPlan() { return current() == null ? "null" : mapPlan; }

    static CarStation finalDestination() {
        CarStation current = current();
        if (current == null) return null;
        try {
            JSONObject plan = new JSONObject(mapPlan);
            org.json.JSONArray stages = plan.optJSONArray("remaining");
            if (stages != null && stages.length() > 0) {
                JSONObject end = stages.getJSONObject(stages.length() - 1);
                return new CarStation(end.getString("name"), end.getDouble("latitude"),
                    end.getDouble("longitude"), -1, -1, true, false);
            }
            return plan.optBoolean("direct") ? current : null;
        } catch (JSONException invalid) {
            return null;
        }
    }

    static void update(String result) {
        try {
            JSONObject json = new JSONObject(result);
            double lat = json.getDouble("latitude");
            double lng = json.getDouble("longitude");
            double km = json.getDouble("km");
            double arrival = json.getDouble("arrival");
            String name = json.getString("name").strip();
            if (name.isEmpty() || !(Math.abs(lat) <= 90) || !(Math.abs(lng) <= 180) ||
                    !(km >= 0 && km <= 15000) || !Double.isFinite(arrival) || arrival > 100) {
                clear();
                return;
            }
            selected = new CarStation(name, lat, lng, (int) Math.round(km),
                (int) Math.round(Math.max(0, arrival)), arrival >= 0, json.optBoolean("live"));
            mapPlan = json.toString();
            updatedAt = SystemClock.elapsedRealtime();
        } catch (JSONException | NullPointerException invalid) {
            clear();
        }
    }

    static void clear() { selected = null; mapPlan = "null"; }

    static CarStation current() {
        long age = SystemClock.elapsedRealtime() - updatedAt;
        if (selected == null || age > 60 * 60_000) return null;
        if (!selected.live() || age <= 20_000) return selected;
        // An old live projection must never be offered as a current range estimate.
        return new CarStation(selected.name(), selected.latitude(), selected.longitude(), -1, -1, false, false);
    }
}
