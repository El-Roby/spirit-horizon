package fr.spirit.horizon.live;

import net.prototux.aare.R;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import androidx.annotation.NonNull;
import androidx.car.app.AppManager;
import androidx.car.app.CarAppService;
import androidx.car.app.CarContext;
import androidx.car.app.CarToast;
import androidx.car.app.Screen;
import androidx.car.app.Session;
import androidx.car.app.hardware.CarHardwareManager;
import androidx.car.app.hardware.common.CarValue;
import androidx.car.app.hardware.common.OnCarDataAvailableListener;
import androidx.car.app.hardware.info.CarInfo;
import androidx.car.app.hardware.info.EnergyLevel;
import androidx.car.app.model.Action;
import androidx.car.app.model.ActionStrip;
import androidx.car.app.model.CarIcon;
import androidx.core.graphics.drawable.IconCompat;
import androidx.car.app.model.Template;
import androidx.car.app.navigation.model.NavigationTemplate;
import androidx.car.app.validation.HostValidator;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;
import java.util.Objects;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import androidx.car.app.model.ItemList;
import androidx.car.app.model.ListTemplate;
import androidx.car.app.model.ParkedOnlyOnClickListener;
import androidx.car.app.model.Row;

public final class HorizonMapService extends CarAppService {
    private static final String ACTION_RECHARGE = "fr.spirit.horizon.live.RECHARGE";
    @Override public @NonNull HostValidator createHostValidator() {
        return SpiritCarService.trustedHosts(this);
    }

    @Override public @NonNull Session onCreateSession() {
        return new Session() {
            private MapScreen map;

            @Override public @NonNull Screen onCreateScreen(@NonNull Intent intent) {
                map = new MapScreen(getCarContext());
                onNewIntent(intent);
                return map;
            }

            @Override public void onNewIntent(@NonNull Intent intent) {
                if (ACTION_RECHARGE.equals(intent.getAction()) && map != null) map.queueRecharge(intent.getStringExtra("nearbyChargers"));
            }
        };
    }

    private static final class MapScreen extends Screen implements DefaultLifecycleObserver {
        private final Handler handler = new Handler(Looper.getMainLooper());
        private final CarMapSurface surface;
        private final CarGuidance guidance;
        private CarStation shown;
        private boolean rechargeOpen;
        private boolean rechargeSelected;
        private boolean rechargeRequested;
        private String nearbyChargers;
        private CarStation selectedNearby;
        private final Runnable showRecharge = this::openRequestedRecharge;

        private void openRequestedRecharge() {
            rechargeRequested = false;
            if (!getLifecycle().getCurrentState().isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) return;
            if (guidanceActiveDestination() != null) openRecharge();
            else if (!openNearbyChargers()) openPlanner();
        }
        private CarInfo carInfo;
        // V0.53 : barre du haut réduite à « ⋯ » ; un appui (sur « ⋯ » ou sur la carte) l'affiche 8 s.
        private static final long STRIP_MS = 8000;
        private boolean stripOpen;
        private final Runnable collapse = () -> { stripOpen = false; invalidate(); };
        private final OnCarDataAvailableListener<EnergyLevel> energy = this::onEnergyLevel;

        private void onEnergyLevel(EnergyLevel level) {
            if (carInfo == null) return;
            CarValue<Float> battery = level.getBatteryPercent();
            Float percent = battery.getValue();
            Float validPercent = battery.getStatus() == CarValue.STATUS_SUCCESS &&
                percent != null && Float.isFinite(percent) && percent >= 0 && percent <= 100 ?
                percent : null;
            CarStation.vehicleBattery = validPercent == null ? null :
                new CarStation.VehicleBattery(validPercent, battery.getTimestampMillis());
            surface.setVehicleBattery(validPercent);
            if (rechargeRequested && validPercent != null) scheduleRecharge(0);
        }
        private final Runnable refresh = new Runnable() {
            @Override public void run() {
                surface.refresh();
                if (!Objects.equals(shown, CarStation.current())) {
                    // Nouvelle destination : boutons visibles pour pouvoir appuyer sur « Démarrer ».
                    if (CarStation.current() != null) openStrip(); else invalidate();
                }
                handler.postDelayed(this, 3000);
            }
        };

        MapScreen(CarContext context) {
            super(context);
            surface = new CarMapSurface(context);
            guidance = new CarGuidance(context, surface, this::invalidate);
            getLifecycle().addObserver(this);
        }

        @Override public void onStart(@NonNull LifecycleOwner owner) {
            getCarContext().getCarService(AppManager.class).setSurfaceCallback(surface);
            surface.setOnTap(this::openStrip);
            handler.post(refresh);
            if (rechargeRequested) scheduleRecharge(2500);
            if (!rechargeOpen) guidance.startTracking();
            rechargeOpen = false;
            if (selectedNearby != null) {
                CarStation charger = selectedNearby;
                selectedNearby = null;
                CarStation.clear();
                guidance.start(charger, "null");
            }
            if (rechargeSelected) {
                rechargeSelected = false;
                CarStation current = CarStation.current();
                if (current != null && current.reachable()) guidance.start(current, CarStation.mapPlan());
            }
            try {
                carInfo = getCarContext().getCarService(CarHardwareManager.class).getCarInfo();
                carInfo.addEnergyLevelListener(getCarContext().getMainExecutor(), energy);
            } catch (RuntimeException unavailable) {
                android.util.Log.i("SpiritCarMap", "Lecture batterie via l’hôte indisponible", unavailable);
                carInfo = null;
            }
        }

        @Override public void onDestroy(@NonNull LifecycleOwner owner) {
            guidance.stopTracking();
        }

        @Override public void onStop(@NonNull LifecycleOwner owner) {
            if (!rechargeOpen) guidance.stopTracking();
            handler.removeCallbacks(refresh);
            handler.removeCallbacks(showRecharge);
            handler.removeCallbacks(collapse);
            stripOpen = false;
            if (carInfo != null) {
                CarInfo active = carInfo;
                carInfo = null;
                try {
                    active.removeEnergyLevelListener(energy);
                } catch (RuntimeException unavailable) {
                    android.util.Log.i("SpiritCarMap", "Hôte déconnecté", unavailable);
                }
            }
            CarStation.vehicleBattery = null;
            surface.setVehicleBattery(null);
            getCarContext().getCarService(AppManager.class).setSurfaceCallback(null);
            surface.close();
        }

        @Override public @NonNull Template onGetTemplate() {
            shown = CarStation.current();
            // V0.53 : pas de flèche retour (la carte est le premier écran : elle ne faisait rien).
            ActionStrip.Builder actions = new ActionStrip.Builder();
            if (guidance.active()) {
                actions.addAction(new Action.Builder().setTitle("Arrêter")
                    .setOnClickListener(() -> {
                        guidance.finishTrip(false);
                        invalidate();
                    }).build());
                if (stripOpen) {
                    actions.addAction(new Action.Builder().setTitle(guidance.muted() ? "Activer voix" : "Couper voix")
                        .setOnClickListener(guidance::toggleVoice).build());
                    actions.addAction(voiceAction());
                } else {
                    actions.addAction(moreAction());
                    if (guidance.detourAvailable()) actions.addAction(new Action.Builder().setTitle("Dévier")
                        .setOnClickListener(guidance::acceptDetour).build());
                }
                if (guidance.canContinue()) {
                    actions.addAction(new Action.Builder().setTitle("Reprendre")
                        .setOnClickListener(androidx.car.app.model.ParkedOnlyOnClickListener.create(guidance::next))
                        .build());
                } else if (stripOpen) {
                    actions.addAction(rechargeAction());
                }
            } else if (!stripOpen) {
                actions.addAction(moreAction());
            } else {
                actions.addAction(new Action.Builder().setTitle("Planifier")
                    .setOnClickListener(androidx.car.app.model.ParkedOnlyOnClickListener.create(this::openPlanner))
                    .build());
                if (shown != null && shown.reachable()) {
                    CarStation destination = shown;
                    actions.addAction(new Action.Builder().setTitle("Démarrer")
                        .setOnClickListener(androidx.car.app.model.ParkedOnlyOnClickListener.create(() -> {
                            if (destination.equals(CarStation.current())) {
                                guidance.start(destination, CarStation.mapPlan());
                            }
                        })).build());
                    actions.addAction(new Action.Builder().setTitle("Maps sur S23")
                        .setOnClickListener(() -> openMaps(destination)).build());
                }
                actions.addAction(voiceAction());
            }
            ActionStrip.Builder mapActions = new ActionStrip.Builder().addAction(Action.PAN);
            if (guidance.active()) {
                // Bascule vue large du trajet / suivi rapproché (icône seule : règle de la barre de carte).
                mapActions.addAction(new Action.Builder()
                    .setIcon(new CarIcon.Builder(IconCompat.createWithResource(getCarContext(),
                        surface.overview() ? R.drawable.ic_vue_proche : R.drawable.ic_vue_trajet)).build())
                    .setOnClickListener(() -> { surface.setOverview(!surface.overview()); invalidate(); })
                    .build());
            } else if (surface.overview()) {
                surface.setOverview(false);
            }
            // Zoom + / − (icônes seules ; 4 actions au plus dans la barre de carte).
            mapActions.addAction(new Action.Builder()
                .setIcon(new CarIcon.Builder(IconCompat.createWithResource(getCarContext(), R.drawable.ic_zoom_in)).build())
                .setOnClickListener(() -> surface.zoom(1.6f)).build());
            mapActions.addAction(new Action.Builder()
                .setIcon(new CarIcon.Builder(IconCompat.createWithResource(getCarContext(), R.drawable.ic_zoom_out)).build())
                .setOnClickListener(() -> surface.zoom(0.625f)).build());
            return new NavigationTemplate.Builder()
                .setActionStrip(actions.build())
                .setMapActionStrip(mapActions.build())
                .build();
        }

        /** Thor Voix : réglages de la voix (bavardage, moteur, voix). */
        private Action voiceAction() {
            return new Action.Builder().setTitle("Voix")
                .setOnClickListener(() -> getScreenManager().push(new VoiceSettingsScreen(getCarContext(), guidance))).build();
        }

        private Action moreAction() {
            return new Action.Builder()
                .setIcon(new CarIcon.Builder(IconCompat.createWithResource(getCarContext(), R.drawable.ic_more)).build())
                .setOnClickListener(this::openStrip).build();
        }

        private void openStrip() {
            stripOpen = true;
            handler.removeCallbacks(collapse);
            handler.postDelayed(collapse, STRIP_MS);
            invalidate();
        }

        private void queueRecharge(String chargers) {
            nearbyChargers = chargers;
            rechargeRequested = true;
            if (getLifecycle().getCurrentState().isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
                scheduleRecharge(CarStation.vehicleBattery == null ? 2500 : 0);
            }
        }

        private void scheduleRecharge(long delay) {
            handler.removeCallbacks(showRecharge);
            handler.postDelayed(showRecharge, delay);
        }

        private CarStation guidanceActiveDestination() {
            return guidance.active() ? guidance.finalDestination() : CarStation.finalDestination();
        }

        private Action rechargeAction() {
            return new Action.Builder().setTitle(guidance.needsRecharge() ? "Borne plus proche" : "Voir les bornes")
                .setOnClickListener(androidx.car.app.model.ParkedOnlyOnClickListener.create(this::openRecharge)).build();
        }

        private void openRecharge() {
            CarStation.VehicleBattery reading = CarStation.vehicleBattery;
            CarStation destination = guidanceActiveDestination();
            if (reading == null || destination == null) {
                CarToast.makeText(getCarContext(), reading == null ? "Attends la batterie via SYNC" :
                    "Planifie d’abord la destination", CarToast.LENGTH_LONG).show();
                return;
            }
            boolean wasGuiding = guidance.active();
            rechargeOpen = true;
            getScreenManager().push(CarPlannerScreen.recharge(getCarContext(),
                reading.percent(), destination, wasGuiding ? guidance.currentTarget() : CarStation.current(),
                () -> rechargeSelected = wasGuiding));
        }

        private boolean openNearbyChargers() {
            if (nearbyChargers == null) return false;
            JSONArray chargers;
            try {
                chargers = new JSONArray(nearbyChargers);
            } catch (JSONException invalid) {
                return false;
            }
            nearbyChargers = null;
            ItemList.Builder rows = new ItemList.Builder();
            int count = 0;
            for (int i = 0; i < Math.min(3, chargers.length()); i++) {
                JSONObject data = chargers.optJSONObject(i);
                if (data == null) continue;
                String name = data.optString("name").strip();
                double lat = data.optDouble("latitude");
                double lon = data.optDouble("longitude");
                double distance = data.optDouble("distance");
                if (name.isEmpty() || !(Math.abs(lat) <= 90) || !(Math.abs(lon) <= 180) ||
                        !(distance >= 0 && distance <= 60)) continue;
                int power = data.optInt("power");
                int free = data.optInt("free", -1);
                int total = data.optInt("total", -1);
                CarStation destination = new CarStation(name, lat, lon, -1, -1, true, false);
                Row.Builder row = new Row.Builder().setTitle(name).setBrowsable(true)
                    .addText(String.format(java.util.Locale.FRANCE, "%d kW · À %.1f km à vol d’oiseau", power, distance))
                    .addText(free >= 0 && total > 0 && free <= total ? free + " sur " + total + " libres" : "Disponibilité inconnue");
                RechargeNetwork network = RechargeNetwork.identify(name + " " + data.optString("operator"));
                if (network != null) row.setImage(network.rowIcon(getCarContext()), Row.IMAGE_TYPE_SMALL);
                rows.addItem(row.setOnClickListener(ParkedOnlyOnClickListener.create(() -> {
                    selectedNearby = destination;
                    getScreenManager().pop();
                })).build());
                count++;
            }
            if (count == 0) return false;
            ItemList list = rows.build();
            getScreenManager().push(new Screen(getCarContext()) {
                @Override public @NonNull Template onGetTemplate() {
                    return new ListTemplate.Builder().setTitle("Recharge à proximité")
                        .setHeaderAction(Action.BACK).setSingleList(list).build();
                }
            });
            return true;
        }

        private void openPlanner() {
            CarStation.VehicleBattery reading = CarStation.vehicleBattery;
            if (reading == null) {
                CarToast.makeText(getCarContext(), "Attends la batterie via SYNC", CarToast.LENGTH_LONG).show();
                return;
            }
            getScreenManager().push(CarPlannerScreen.search(getCarContext(), reading.percent(), guidance.currentFix()));
        }

        private void openMaps(CarStation destination) {
            CarStation current = CarStation.current();
            if (current == null || !current.reachable() || current.latitude() != destination.latitude() ||
                    current.longitude() != destination.longitude()) {
                CarToast.makeText(getCarContext(), "Trajet expiré. Relance la planification.",
                    CarToast.LENGTH_LONG).show();
                invalidate();
                return;
            }
            try {
                getCarContext().startActivity(MapsNavigation.directions(current.latitude(), current.longitude())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                CarToast.makeText(getCarContext(), "Demande envoyée. Si Maps reste fermé, ouvre Spirit sur le S23.",
                    CarToast.LENGTH_LONG).show();
            } catch (ActivityNotFoundException | IllegalArgumentException | SecurityException unavailable) {
                CarToast.makeText(getCarContext(), "Ouvre Spirit sur le téléphone pour lancer Maps",
                    CarToast.LENGTH_SHORT).show();
            }
        }
    }
}
