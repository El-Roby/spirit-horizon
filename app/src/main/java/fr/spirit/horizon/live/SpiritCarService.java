package fr.spirit.horizon.live;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import androidx.annotation.NonNull;
import androidx.car.app.CarAppService;
import androidx.car.app.CarContext;
import androidx.car.app.CarToast;
import androidx.car.app.Screen;
import androidx.car.app.Session;
import androidx.car.app.model.Action;
import androidx.car.app.model.ItemList;
import androidx.car.app.model.ListTemplate;
import androidx.car.app.model.ParkedOnlyOnClickListener;
import androidx.car.app.model.Pane;
import androidx.car.app.model.PaneTemplate;
import androidx.car.app.model.Row;
import androidx.car.app.model.Template;
import androidx.car.app.validation.HostValidator;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;
import java.util.Objects;
import org.json.JSONArray;
import org.json.JSONObject;

public final class SpiritCarService extends CarAppService {
    static CarCommand command;
    @Override public @NonNull HostValidator createHostValidator() {
        return trustedHosts(this);
    }

    static HostValidator trustedHosts(android.content.Context context) {
        return new HostValidator.Builder(context)
            .addAllowedHosts(androidx.car.app.R.array.hosts_allowlist_sample)
            .addAllowedHost("net.prototux.aare",
                "9f95ba2ba68b51869f390d713fb42160cb34021b99101181b2fba688d5f271dd")
            .addAllowedHost("net.prototux.aare",
                "63ef0de1db2c09bb7fb25ce7ea4adc3538af423b885278b59df2889c7f18286f")
            // V0.55 : fork « AARE Spirit » (installé à côté d'AARE), signé avec la clé debug du Mac.
            .addAllowedHost("net.prototux.aare.spirit",
                "9f95ba2ba68b51869f390d713fb42160cb34021b99101181b2fba688d5f271dd")
            .build();
    }

    @Override public @NonNull Session onCreateSession() {
        return new Session() {
            @Override public @NonNull Screen onCreateScreen(@NonNull Intent intent) {
                return new ChargingScreen(getCarContext());
            }
        };
    }

    static PaneTemplate stationTemplate(CarStation station, Runnable guide) {
        return stationTemplate(station, guide, null);
    }

    private static PaneTemplate stationTemplate(CarStation station, Runnable guide, Runnable choose) {
        String name = station == null ? "Aucune borne sélectionnée" : station.name();
        String source = station == null ? "Choisis Avec recharge sur le téléphone, à l’arrêt." :
            station.live() ? "GPS et Vgate" : "Dernier plan sur le téléphone";
        String distance = station == null ? "—" : station.kilometers() < 0 ?
            "Estimation expirée" : station.kilometers() + " km";
        String battery = station == null ? "En attente d’un trajet" : station.arrival() < 0 ?
            "Ouvre Spirit sur le téléphone à l’arrêt" : station.reachable() ?
            station.arrival() + " % estimés à la borne" : "Hors autonomie estimée";
        Pane.Builder pane = new Pane.Builder()
            .addRow(new Row.Builder().setTitle("Borne").addText(name).addText(source).build())
            .addRow(new Row.Builder().setTitle("Distance et batterie").addText(distance).addText(battery).build());
        if (station != null && station.reachable()) {
            pane.addAction(new Action.Builder().setTitle("Maps sur le téléphone").setOnClickListener(guide::run).build());
        }
        if (choose != null) {
            pane.addAction(new Action.Builder().setTitle("Autres bornes")
                .setOnClickListener(ParkedOnlyOnClickListener.create(choose::run)).build());
        }
        return new PaneTemplate.Builder(pane.build()).setTitle("Prochaine borne")
            .setHeaderAction(Action.APP_ICON).build();
    }

    private static final class AlternativesScreen extends Screen {
        private JSONArray options;
        private String message;
        private boolean loading = true;
        private boolean started;

        AlternativesScreen(CarContext context) { super(context); }

        @Override public @NonNull Template onGetTemplate() {
            if (!started) {
                started = true;
                new Handler(Looper.getMainLooper()).post(() -> request(-1));
            }
            ListTemplate.Builder template = new ListTemplate.Builder()
                .setTitle("Choisir une borne").setHeaderAction(Action.BACK);
            if (loading) return template.setLoading(true).build();
            ItemList.Builder rows = new ItemList.Builder();
            if (message != null) rows.setNoItemsMessage(message);
            if (options != null) for (int index = 0; index < options.length(); index++) {
                JSONObject option = options.optJSONObject(index);
                if (option == null) continue;
                int selection = index;
                rows.addItem(new Row.Builder().setTitle(option.optString("name"))
                    .addText(Math.round(option.optDouble("km")) + " km • " +
                        Math.round(option.optDouble("arrival")) + " % estimés • " +
                        Math.round(option.optDouble("power")) + " kW")
                    .setOnClickListener(ParkedOnlyOnClickListener.create(() -> request(selection)))
                    .build());
            }
            return template.setSingleList(rows.build()).build();
        }

        private void request(int index) {
            CarCommand bridge = command;
            loading = true;
            invalidate();
            if (bridge == null) {
                finishRequest(index, null);
                return;
            }
            bridge.execute(index, result -> finishRequest(index, result));
        }

        private void finishRequest(int index, JSONObject result) {
            if (getLifecycle().getCurrentState() == androidx.lifecycle.Lifecycle.State.DESTROYED) return;
            loading = false;
            if (index >= 0 && result != null && !result.has("error")) {
                finish();
                return;
            }
            options = result == null ? null : result.optJSONArray("options");
            message = result == null ? "Garde le trajet ouvert sur le téléphone et réessaie." :
                result.optString("error", "Aucune autre borne trouvée.");
            invalidate();
        }
    }

    private static final class ChargingScreen extends Screen implements DefaultLifecycleObserver {
        private final Handler handler = new Handler(Looper.getMainLooper());
        private CarStation displayed;
        private boolean canChoose;
        private final Runnable refresh = new Runnable() {
            @Override public void run() {
                if (!Objects.equals(displayed, CarStation.current()) || canChoose != (command != null)) invalidate();
                handler.postDelayed(this, 5000);
            }
        };

        ChargingScreen(CarContext context) {
            super(context);
            getLifecycle().addObserver(this);
        }

        @Override public void onStart(@NonNull LifecycleOwner owner) { handler.post(refresh); }
        @Override public void onStop(@NonNull LifecycleOwner owner) { handler.removeCallbacks(refresh); }

        @Override public @NonNull Template onGetTemplate() {
            displayed = CarStation.current();
            canChoose = command != null;
            CarStation station = displayed;
            return stationTemplate(station, () -> navigate(station),
                station != null && command != null ?
                    () -> getScreenManager().push(new AlternativesScreen(getCarContext())) : null);
        }

        private void navigate(CarStation station) {
            CarStation current = CarStation.current();
            if (station == null || current == null || !current.reachable() ||
                    current.latitude() != station.latitude() || current.longitude() != station.longitude()) {
                invalidate();
                return;
            }
            try {
                getCarContext().startActivity(MapsNavigation.directions(current.latitude(), current.longitude())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (ActivityNotFoundException | IllegalArgumentException | SecurityException unavailable) {
                CarToast.makeText(getCarContext(), "Ouvre Spirit sur le téléphone pour lancer Maps", CarToast.LENGTH_SHORT).show();
            }
        }
    }
}
