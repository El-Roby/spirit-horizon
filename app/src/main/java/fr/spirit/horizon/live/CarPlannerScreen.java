package fr.spirit.horizon.live;

import android.Manifest;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationManager;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import androidx.annotation.NonNull;
import androidx.car.app.CarContext;
import androidx.car.app.Screen;
import androidx.car.app.hardware.CarHardwareManager;
import androidx.car.app.hardware.common.CarValue;
import androidx.car.app.hardware.common.OnCarDataAvailableListener;
import androidx.car.app.hardware.info.CarHardwareLocation;
import androidx.car.app.hardware.info.CarSensors;
import androidx.car.app.model.Action;
import androidx.car.app.model.ItemList;
import androidx.car.app.model.ListTemplate;
import androidx.car.app.model.ParkedOnlyOnClickListener;
import androidx.car.app.model.Row;
import androidx.car.app.model.SearchTemplate;
import androidx.car.app.model.Template;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;
import java.io.IOException;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class CarPlannerScreen extends Screen {
    private final SavedDestinations saved;
    private final JSONArray near;
    private final double battery;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final WebView browser;
    private boolean busy;
    private boolean closed;
    private JSONArray places = new JSONArray();
    private String message = "Saisis une ville ou une adresse, puis valide.";
    private int requestId;
    private String query = "";
    private final Runnable suggest = this::searchPlaces;
    private JSONObject preset;
    private CarStation plannedStop;
    private Runnable onRechargeSelected;

    static Screen search(CarContext context, double battery, android.location.Location fix) {
        return new CarPlannerScreen(context, battery, fix);
    }

    static Screen recharge(CarContext context, double battery, CarStation destination, CarStation plannedStop,
                           Runnable onRechargeSelected) {
        CarPlannerScreen planner = new CarPlannerScreen(context, battery, null);
        planner.plannedStop = plannedStop;
        planner.onRechargeSelected = onRechargeSelected;
        planner.preset = object("coordinates", new JSONArray(java.util.List.of(destination.longitude(), destination.latitude())), "label", destination.name());
        return planner;
    }

    private CarPlannerScreen(CarContext context, double battery, android.location.Location fix) {
        super(context);
        this.saved = new SavedDestinations(context);
        this.near = fix == null ? null : new JSONArray(java.util.List.of(
            Math.round(fix.getLongitude() * 100.0) / 100.0, Math.round(fix.getLatitude() * 100.0) / 100.0));
        this.battery = battery;
        browser = new WebView(context);
        browser.getSettings().setJavaScriptEnabled(true);
        browser.getSettings().setAllowFileAccess(false);
        browser.getSettings().setAllowContentAccess(false);
        browser.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) { return true; }
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                android.net.Uri url = request.getUrl();
                if (!"https".equals(url.getScheme()) ||
                        !"appassets.androidplatform.net".equals(url.getHost())) return null;
                String path = url.getPath();
                if (path == null || !path.matches("/assets/[a-z0-9.-]+") || path.contains("..")) {
                    return new WebResourceResponse("text/plain", "UTF-8", null);
                }
                String type = path.endsWith(".mjs") ? "text/javascript" :
                    path.endsWith(".json") ? "application/json" : "text/html";
                try {
                    return new WebResourceResponse(type, "UTF-8", context.getAssets().open(path.substring(8)));
                } catch (IOException missing) {
                    return new WebResourceResponse("text/plain", "UTF-8", null);
                }
            }
        });
        browser.loadUrl("https://appassets.androidplatform.net/assets/car-planner.html");
        getLifecycle().addObserver(new DefaultLifecycleObserver() {
            @Override public void onDestroy(@NonNull LifecycleOwner owner) {
                closed = true;
                main.removeCallbacksAndMessages(null);
                browser.destroy();
            }
        });
    }

    @Override public @NonNull Template onGetTemplate() {
        if (preset != null) {
            JSONObject destination = preset;
            preset = null;
            main.post(() -> {
                if (!closed) getScreenManager().push(new ChoicesScreen(destination));
            });
        }
        ItemList.Builder rows = new ItemList.Builder().setNoItemsMessage(message);
        if (query.isBlank()) {
            java.util.List<SavedDestinations.Entry> favorites = saved.entries();
            for (String shortcut : java.util.List.of("Maison", "Travail")) {
                SavedDestinations.Entry entry = favorites.stream()
                    .filter(candidate -> shortcut.equals(candidate.shortcut())).findFirst().orElse(null);
                Row.Builder row = new Row.Builder().setTitle(shortcut);
                if (entry != null) {
                    row.addText(entry.place().optString("label"));
                    row.setOnClickListener(ParkedOnlyOnClickListener.create(() ->
                        getScreenManager().push(new ChoicesScreen(entry.place()))));
                } else {
                    row.addText("Ajouter une adresse");
                }
                rows.addItem(row.build());
            }
            for (SavedDestinations.Entry entry : favorites) {
                if (entry.shortcut() != null) continue;
                Row.Builder row = new Row.Builder().setTitle(entry.place().optString("label"));
                String detail = entry.place().optString("detail");
                if (!detail.isBlank()) row.addText(detail);
                rows.addItem(row.setOnClickListener(ParkedOnlyOnClickListener.create(() ->
                    getScreenManager().push(new ChoicesScreen(entry.place())))).build());
            }
            if (!favorites.isEmpty()) {
                rows.addItem(new Row.Builder().setTitle("Gérer Maison, Travail et favoris")
                    .setOnClickListener(ParkedOnlyOnClickListener.create(() -> getScreenManager().push(new SavedScreen())))
                    .build());
            }
        } else {
            for (int index = 0; index < places.length(); index++) {
                JSONObject place = places.optJSONObject(index);
                if (place == null) continue;
                Row.Builder row = new Row.Builder().setTitle(place.optString("label"));
                String detail = place.optString("detail");
                if (!detail.isBlank()) row.addText(detail);
                rows.addItem(row.setOnClickListener(ParkedOnlyOnClickListener.create(() -> {
                    if (!busy) getScreenManager().push(new DestinationScreen(place, null));
                })).build());
            }
        }
        SearchTemplate.Builder search = new SearchTemplate.Builder(new SearchTemplate.SearchCallback() {
            @Override public void onSearchTextChanged(@NonNull String text) {
                updateQuery(text, false);
            }
            @Override public void onSearchSubmitted(@NonNull String text) {
                updateQuery(text, true);
            }
        }).setHeaderAction(Action.BACK).setSearchHint("Ville, adresse ou lieu").setShowKeyboardByDefault(false);
        return search.setItemList(rows.build()).build();
    }

    private void updateQuery(String text, boolean submitted) {
        String next = text.strip();
        if (next.equals(query)) {
            if (submitted && next.length() >= 3 && (main.hasCallbacks(suggest) || (!busy && places.length() == 0))) {
                main.removeCallbacks(suggest);
                searchPlaces();
            }
            return;
        }
        query = next;
        requestId++;
        main.removeCallbacks(suggest);
        busy = next.length() >= 3;
        if (busy) {
            if (submitted) searchPlaces();
            else main.postDelayed(suggest, 300);
        } else {
            places = new JSONArray();
            message = next.isBlank() ? "Cherche une adresse pour enregistrer Maison, Travail ou un favori." : "Saisis au moins trois caractères.";
            invalidate();
        }
    }

    private void searchPlaces() {
        if (closed || query.length() < 3) return;
        busy = true;
        run("search", object("query", query, "near", near), reply -> {
            busy = false;
            places = reply.optJSONArray("data");
            if (places == null) places = new JSONArray();
            message = reply.optString("error", "Aucun résultat.");
            invalidate();
        });
    }

    private final class SavedScreen extends Screen {
        SavedScreen() {
            super(CarPlannerScreen.this.getCarContext());
            getLifecycle().addObserver(new DefaultLifecycleObserver() {
                @Override public void onStart(@NonNull LifecycleOwner owner) { invalidate(); }
            });
        }

        @Override public @NonNull Template onGetTemplate() {
            ItemList.Builder items = new ItemList.Builder().setNoItemsMessage("Aucune destination enregistrée.");
            for (SavedDestinations.Entry entry : saved.entries()) {
                String label = entry.place().optString("label");
                Row.Builder row = new Row.Builder().setTitle(entry.shortcut() == null ? label : entry.shortcut());
                if (entry.shortcut() != null) row.addText(label);
                items.addItem(row.setOnClickListener(ParkedOnlyOnClickListener.create(() ->
                    getScreenManager().push(new DestinationScreen(entry.place(), entry.key())))).build());
            }
            return new ListTemplate.Builder().setTitle("Destinations enregistrées").setHeaderAction(Action.BACK)
                .setSingleList(items.build()).build();
        }
    }

    private final class DestinationScreen extends Screen {
        private final JSONObject place;
        private final String savedKey;

        DestinationScreen(JSONObject place, String savedKey) {
            super(CarPlannerScreen.this.getCarContext());
            this.place = place;
            this.savedKey = savedKey;
        }

        private Row action(String title, Runnable click) {
            return new Row.Builder().setTitle(title)
                .setOnClickListener(ParkedOnlyOnClickListener.create(click::run)).build();
        }

        @Override public @NonNull Template onGetTemplate() {
            ItemList.Builder items = new ItemList.Builder();
            Row.Builder route = new Row.Builder().setTitle("Calculer l’itinéraire");
            String detail = place.optString("detail");
            if (!detail.isBlank()) route.addText(detail);
            items.addItem(route.setOnClickListener(ParkedOnlyOnClickListener.create(() ->
                getScreenManager().push(new ChoicesScreen(place)))).build());
            if (savedKey != null) {
                items.addItem(action("Retirer des destinations enregistrées", () -> {
                    saved.remove(savedKey);
                    CarPlannerScreen.this.invalidate();
                    getScreenManager().pop();
                }));
            } else {
                items.addItem(action(saved.isFavorite(place) ? "Retirer des favoris" : "Ajouter aux favoris", () -> {
                    if (!saved.toggleFavorite(place)) androidx.car.app.CarToast.makeText(getCarContext(),
                        "Retire un favori avant d’en ajouter un autre", androidx.car.app.CarToast.LENGTH_LONG).show();
                    CarPlannerScreen.this.invalidate();
                    invalidate();
                }));
                items.addItem(action("Définir comme Maison", () -> saveShortcut("home")));
                items.addItem(action("Définir comme Travail", () -> saveShortcut("work")));
            }
            return new ListTemplate.Builder().setTitle(place.optString("label")).setHeaderAction(Action.BACK)
                .setSingleList(items.build()).build();
        }

        private void saveShortcut(String key) {
            saved.save(key, place);
            CarPlannerScreen.this.invalidate();
            getScreenManager().pop();
        }
    }

    private final class ChoicesScreen extends Screen {
        private final JSONObject destination;
        private final CancellationSignal gps = new CancellationSignal();
        private CarSensors sensors;
        private boolean located;
        private long locateStartedAt;
        private boolean pendingStops;
        private final OnCarDataAvailableListener<CarHardwareLocation> carLocation = reading -> {
            CarValue<Location> fix = reading.getLocation();
            if (fix.getStatus() == CarValue.STATUS_SUCCESS) usePosition(fix.getValue());
        };
        private final Runnable timeout = () -> {
            stopLocation();
            finishWith("Position GPS indisponible. Retourne à la recherche pour réessayer.");
        };
        private JSONArray choices = new JSONArray();
        private String message = "";
        private boolean loading = true;
        private JSONObject availability;
        private final Runnable refreshAvailability = this::readAvailability;
        private boolean started;

        ChoicesScreen(JSONObject destination) {
            super(CarPlannerScreen.this.getCarContext());
            this.destination = destination;
            getLifecycle().addObserver(new DefaultLifecycleObserver() {
                @Override public void onStart(@NonNull LifecycleOwner owner) {
                    if (choices.length() > 0) main.post(refreshAvailability);
                }

                @Override public void onStop(@NonNull LifecycleOwner owner) {
                    main.removeCallbacks(refreshAvailability);
                }

                @Override public void onDestroy(@NonNull LifecycleOwner owner) { stopLocation(); }
            });
        }

        @Override public @NonNull Template onGetTemplate() {
            if (!started) {
                started = true;
                main.post(this::calculate);
            }
            ListTemplate.Builder template = new ListTemplate.Builder()
                .setTitle(plannedStop == null ? "Trajet depuis ma position" : "Bornes sur le trajet")
                .setHeaderAction(Action.BACK);
            if (loading) return template.setLoading(true).build();
            ItemList.Builder rows = new ItemList.Builder().setNoItemsMessage(message);
            for (int index = 0; index < choices.length(); index++) {
                JSONObject choice = choices.optJSONObject(index);
                Row.Builder row = new Row.Builder().setTitle(choice.optString("label"));
                RechargeNetwork network = RechargeNetwork.identify(choice.optString("network") + " " + choice.optString("label"));
                if (network != null) row.setImage(network.rowIcon(getCarContext()), Row.IMAGE_TYPE_SMALL);
                String id = choice.optString("id");
                JSONObject live = availability == null ? null : availability.optJSONObject(id);
                int power = choice.optInt("power");
                row.addText((power > 0 ? "CCS " + power + " kW · " : "") +
                    Math.round(choice.optDouble("km")) + " km · " + Math.round(choice.optDouble("arrival")) + " % estimés");
                if (!id.equals("direct")) {
                    String detail = live == null ? (availability == null ? "" : "Disponibilité inconnue") :
                        live.optInt("free") + "/" + live.optInt("total") + " libres (" + live.optString("source", "OFEN") + ")";
                    if (choice.optBoolean("planned")) detail = detail.isEmpty() ? "Arrêt prévu" : "Arrêt prévu · " + detail;
                    if (!detail.isEmpty()) row.addText(detail);
                } else if (choice.optBoolean("belowReserve")) {
                    row.addText("Sous la réserve de 30 %");
                }
                rows.addItem(row
                    .setOnClickListener(ParkedOnlyOnClickListener.create(() -> choose(choice.optString("id"))))
                    .build());
            }
            if (pendingStops) rows.addItem(new Row.Builder().setTitle("Recherche du meilleur arrêt de recharge…")
                .addText("Les bornes s’ajoutent ici dès qu’elles sont calculées").build());
            return template.setSingleList(rows.build()).build();
        }

        private void calculate() {
            if (getLifecycle().getCurrentState() == androidx.lifecycle.Lifecycle.State.DESTROYED) return;
            CarContext context = getCarContext();
            if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                finishWith("Autorise la position précise de Spirit Horizon sur le téléphone.");
                return;
            }
            main.postDelayed(timeout, 18000);
            locateStartedAt = SystemClock.elapsedRealtime();
            // Thor Planif A : comme les GPS des constructeurs, partir tout de suite de la dernière position
            // connue du téléphone (moins de 2 min, précise à 100 m) ; le GPS frais ne sert que de secours.
            Location recent = lastKnown(context);
            if (recent != null) {
                android.util.Log.i("SpiritPlan", "position récente (" + recent.getProvider() + ", " +
                    (System.currentTimeMillis() - recent.getTime()) / 1000 + " s, " + Math.round(recent.getAccuracy()) + " m)");
                usePosition(recent);
                if (located) return;
            }
            try {
                sensors = context.getCarService(CarHardwareManager.class).getCarSensors();
                sensors.addCarHardwareLocationListener(CarSensors.UPDATE_RATE_NORMAL,
                    context.getMainExecutor(), carLocation);
            } catch (RuntimeException unavailable) {
                sensors = null;
            }
            if (located) return;
            try {
                context.getSystemService(LocationManager.class).getCurrentLocation(LocationManager.GPS_PROVIDER,
                    gps, context.getMainExecutor(), this::usePosition);
            } catch (RuntimeException unavailable) {
                if (sensors == null) {
                    stopLocation();
                    finishWith("GPS indisponible.");
                }
            }
        }

        private void usePosition(Location position) {
            if (located || gps.isCanceled() || position == null) return;
            long age = System.currentTimeMillis() - position.getTime();
            if (age < -5000 || age > 120000 || (position.hasAccuracy() && position.getAccuracy() > 100)) return;
            located = true;
            stopLocation();
            android.util.Log.i("SpiritPlan", "position en " + (SystemClock.elapsedRealtime() - locateStartedAt) + " ms");
            long planStartedAt = SystemClock.elapsedRealtime();
            JSONArray point = new JSONArray();
            try { point.put(position.getLongitude()).put(position.getLatitude()); }
            catch (JSONException invalid) { finishWith("Position GPS invalide."); return; }
            JSONObject arguments = object("start", point, "end", destination, "battery", battery);
            if (plannedStop != null) {
                try { arguments.put("planned", new JSONArray(java.util.List.of(plannedStop.longitude(), plannedStop.latitude()))); }
                catch (JSONException ignored) { }
            }
            run("plan", arguments, reply -> {
                if (getLifecycle().getCurrentState() == androidx.lifecycle.Lifecycle.State.DESTROYED) return;
                JSONArray data = reply.optJSONArray("data");
                if (data != null) choices = data;
                android.util.Log.i("SpiritPlan", "premiers choix en " + (SystemClock.elapsedRealtime() - planStartedAt) + " ms");
                finishWith(reply.optString("error", "Aucun trajet compatible trouvé."));
                if (data != null && data.length() > 0) readAlternatives(planStartedAt);
            });
        }

        /** Thor Planif A : les autres bornes, ajoutées à la liste dès qu'elles sont calculées. */
        private void readAlternatives(long planStartedAt) {
            // Thor Planif A2 : une ligne d'attente tant que l'arrêt recommandé et les bornes se calculent.
            pendingStops = true;
            invalidate();
            run("alternatives", new JSONObject(), reply -> {
                pendingStops = false;
                if (!getLifecycle().getCurrentState().isAtLeast(androidx.lifecycle.Lifecycle.State.CREATED)) return;
                JSONArray more = reply.optJSONArray("data");
                if (more != null && more.length() > 0) {
                    JSONArray merged = new JSONArray();
                    for (int i = 0; i < choices.length(); i++) {
                        JSONObject choice = choices.optJSONObject(i);
                        String id = choice == null ? "" : choice.optString("id");
                        if ("direct".equals(id)) merged.put(choice);
                    }
                    for (int i = 0; i < more.length(); i++) merged.put(more.optJSONObject(i));
                    choices = merged;
                }
                invalidate();
                android.util.Log.i("SpiritPlan", "liste complète en " + (SystemClock.elapsedRealtime() - planStartedAt) + " ms");
                readAvailability();
            });
        }

        /** La position la plus récente parmi GPS, fused et réseau, si elle a moins de 2 min et 100 m de précision. */
        private Location lastKnown(CarContext context) {
            LocationManager manager = context.getSystemService(LocationManager.class);
            Location best = null;
            for (String provider : new String[] { LocationManager.GPS_PROVIDER, "fused", LocationManager.NETWORK_PROVIDER }) {
                try {
                    Location candidate = manager.getLastKnownLocation(provider);
                    if (candidate == null) continue;
                    long age = System.currentTimeMillis() - candidate.getTime();
                    if (age < -5000 || age > 120000 || (candidate.hasAccuracy() && candidate.getAccuracy() > 100)) continue;
                    if (best == null || candidate.getTime() > best.getTime()) best = candidate;
                } catch (RuntimeException unavailable) { }
            }
            return best;
        }

        private void readAvailability() {
            if (loading || !getLifecycle().getCurrentState().isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) return;
            run("availability", new JSONObject(), status -> {
                if (!getLifecycle().getCurrentState().isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) return;
                availability = status.optJSONObject("data");
                if (availability == null) availability = new JSONObject();
                invalidate();
                main.removeCallbacks(refreshAvailability);
                main.postDelayed(refreshAvailability, 60000);
            });
        }

        private void stopLocation() {
            main.removeCallbacks(timeout);
            gps.cancel();
            if (sensors != null) {
                try { sensors.removeCarHardwareLocationListener(carLocation); }
                catch (RuntimeException unavailable) { }
                sensors = null;
            }
        }

        private void choose(String id) {
            if (loading) return;
            main.removeCallbacks(refreshAvailability);
            loading = true;
            invalidate();
            run("select", object("id", id), reply -> {
                if (getLifecycle().getCurrentState() == androidx.lifecycle.Lifecycle.State.DESTROYED) return;
                JSONObject plan = reply.optJSONObject("data");
                if (plan == null) {
                    finishWith(reply.optString("error", "Trajet indisponible."));
                    main.post(refreshAvailability);
                    androidx.car.app.CarToast.makeText(getCarContext(), message,
                        androidx.car.app.CarToast.LENGTH_LONG).show();
                    return;
                }
                CarStation.update(plan.toString());
                if (onRechargeSelected != null) onRechargeSelected.run();
                getScreenManager().popToRoot();
            });
        }

        private void finishWith(String detail) {
            message = detail;
            loading = false;
            invalidate();
        }
    }

    private static JSONObject object(Object... pairs) {
        JSONObject data = new JSONObject();
        try {
            for (int index = 0; index < pairs.length; index += 2)
                data.put((String) pairs[index], pairs[index + 1]);
        } catch (JSONException invalid) { throw new IllegalArgumentException(invalid); }
        return data;
    }

    private interface Reply { void accept(JSONObject result); }

    private void run(String command, JSONObject arguments, Reply reply) {
        int id = ++requestId;
        long deadline = SystemClock.elapsedRealtime() + 120000;
        // Thor TomTom : la clé (BuildConfig, hors sources) est donnée à la page avant chaque commande.
        poll(id, deadline, "(window.SPIRIT_TOMTOM_KEY=" + JSONObject.quote(net.prototux.aare.BuildConfig.TOMTOM_KEY) +
            ",window.runCarPlanner?.(" + id + "," + JSONObject.quote(command) + "," + arguments + "))", false, reply);
    }

    private void poll(int id, long deadline, String invocation, boolean started, Reply reply) {
        if (closed || id != requestId) return;
        if (SystemClock.elapsedRealtime() > deadline) {
            reply.accept(object("error", "Délai dépassé. Réessaie."));
            return;
        }
        String script = started ? "window.carPlannerResult ?? null" :
            "typeof window.runCarPlanner === 'function' && (" + invocation + ",true)";
        browser.evaluateJavascript(script, result -> {
            if (closed || id != requestId) return;
            if (started && result != null && result.startsWith("{")) {
                try {
                    JSONObject value = new JSONObject(result);
                    if (value.optInt("id") == id) {
                        reply.accept(value);
                        return;
                    }
                } catch (JSONException ignored) { }
            }
            main.postDelayed(() -> poll(id, deadline, invocation, started || "true".equals(result), reply), 250);
        });
    }
}
