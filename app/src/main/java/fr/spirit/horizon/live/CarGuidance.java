package fr.spirit.horizon.live;

import android.Manifest;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.speech.tts.UtteranceProgressListener;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;
import androidx.car.app.CarContext;
import androidx.car.app.hardware.CarHardwareManager;
import androidx.car.app.hardware.common.CarValue;
import androidx.car.app.hardware.common.OnCarDataAvailableListener;
import androidx.car.app.hardware.info.CarHardwareLocation;
import androidx.car.app.hardware.info.CarSensors;
import androidx.car.app.navigation.NavigationManager;
import androidx.car.app.navigation.NavigationManagerCallback;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class CarGuidance {
    private final CarContext context;
    private final CarMapSurface map;
    private final Runnable changed;
    private record Stage(CarStation station, JSONArray steps) {}
    private final ArrayDeque<Stage> remaining = new ArrayDeque<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final OnCarDataAvailableListener<CarHardwareLocation> fixes = this::receiveHostFix;
    private final LocationListener phoneFixes = this::receivePhoneFix;
    private final Runnable gpsTimeout = this::showGpsUnavailable;
    private LocationManager phoneGps;
    private boolean tracking;
    private long lastHostFix = -6000;
    private long lastPhoneGpsFix = -6000;
    private Location latestFix;
    private String loggedSource;
    private CarSensors sensors;
    private ExecutorService worker;
    private long lastTrafficCheck;
    private boolean checkingTraffic;
    private boolean trafficAnnounced;
    private TrafficDetour.Offer trafficOffer;
    private GuidanceRoute checkedTrafficRoute;
    private GuidanceRoute.Point trafficOrigin;
    private long trafficCheckedAt;
    private TextToSpeech speech;
    private boolean voiceReady;
    private boolean muted;
    private boolean arrived;
    private boolean loading;
    private boolean lowBattery;
    private int generation;
    private int offRoute;
    private int spokenTurn = -1;
    private boolean legAnnounced;
    private int chainedTurn = -1;       // Thor Voix : manœuvre déjà annoncée avec la précédente       // V0.53 : première consigne dite dès le calcul du trajet
    private AudioFocusRequest focus;    // V0.53 : musique baissée pendant une annonce
    private int speaking;
    // V0.54 : trajet transmis à la voiture (combiné Mach-E) via NavigationManager / AARE.
    private NavigationManager navigation;
    private boolean navigating;
    private GuidanceRoute.Turn nextTurn;
    private double nextUntil;
    private int spokenTier = -1;        // palier déjà annoncé pour spokenTurn
    private JSONObject maneuver;        // prochaine manœuvre, envoyée au bandeau
    private long lastRequest;
    private double progress;
    private CarStation target;
    private GuidanceRoute route;
    private Double speedKmh;          // vitesse du dernier point (SYNC ou GPS), km/h
    private double spokenHalo = Double.NaN;
    private int spokenLimit = -1;     // Thor Limites : limite déjà rappelée pour ce dépassement
    private int overCount;            // positions consécutives au-dessus de limite + 5

    CarGuidance(CarContext context, CarMapSurface map, Runnable changed) {
        this.context = context;
        this.map = map;
        this.changed = changed;
    }

    CarStation currentTarget() { return target; }

    Location currentFix() { return usable(latestFix) ? latestFix : null; }

    boolean active() { return target != null; }
    boolean canContinue() { return arrived && !remaining.isEmpty(); }
    boolean muted() { return muted; }

    /* ---------- Thor Voix : niveau de bavardage et choix de la voix (préférences « spirit_voice ») ---------- */

    static final String LEVEL_FULL = "complet", LEVEL_NORMAL = "normal", LEVEL_QUIET = "discret";

    static android.content.SharedPreferences voicePrefs(android.content.Context context) {
        return context.getSharedPreferences("spirit_voice", android.content.Context.MODE_PRIVATE);
    }

    /** Complet (comme avant), Normal (par défaut) ou Discret (une annonce par manœuvre, sans nom de rue). */
    String level() { return voicePrefs(context).getString("level", LEVEL_NORMAL); }

    void setLevel(String level) {
        voicePrefs(context).edit().putString("level", level).apply();
        say(LEVEL_QUIET.equals(level) ? "Mode discret" : LEVEL_FULL.equals(level) ? "Mode complet" : "Mode normal");
    }

    /** Recrée la synthèse avec le moteur et la voix choisis dans les réglages (si le guidage parle). */
    void reloadVoice() {
        if (speech != null) { speech.shutdown(); speech = null; voiceReady = false; }
        if (!muted && active()) initializeSpeech();
    }

    /**
     * La voix choisie dans les réglages, sinon la meilleure voix française installée sur le téléphone
     * (qualité la plus haute, sans réseau : le guidage doit parler même hors couverture).
     */
    static android.speech.tts.Voice bestFrenchVoice(TextToSpeech tts, String wanted) {
        java.util.Set<android.speech.tts.Voice> voices;
        try { voices = tts.getVoices(); } catch (RuntimeException unavailable) { return null; }
        if (voices == null) return null;
        android.speech.tts.Voice best = null;
        for (android.speech.tts.Voice voice : voices) {
            if (voice.getLocale() == null || !"fr".equals(voice.getLocale().getLanguage())) continue;
            if (voice.getFeatures() != null && voice.getFeatures().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)) continue;
            if (wanted != null && wanted.equals(voice.getName())) return voice;
            if (voice.isNetworkConnectionRequired()) continue;
            boolean france = "FR".equals(voice.getLocale().getCountry());
            if (best == null || voice.getQuality() > best.getQuality() ||
                (voice.getQuality() == best.getQuality() && france && !"FR".equals(best.getLocale().getCountry()))) best = voice;
        }
        return best;
    }
    boolean needsRecharge() { return active() && lowBattery; }

    CarStation finalDestination() {
        return remaining.isEmpty() ? target : remaining.peekLast().station();
    }

    void start(CarStation destination, String plan) {
        stop();
        target = destination;
        try {
            JSONObject planned = new JSONObject(plan);
            usePlannedSteps(planned.optJSONArray("guidanceSteps"));
            JSONArray stages = planned.optJSONArray("remaining");
            if (stages != null) for (int i = 0; i < stages.length(); i++) {
                JSONObject stage = stages.getJSONObject(i);
                remaining.add(new Stage(new CarStation(stage.getString("name"), stage.getDouble("latitude"),
                    stage.getDouble("longitude"), -1, -1, true, false), stage.optJSONArray("guidanceSteps")));
            }
        } catch (Exception invalid) {
            remaining.clear();
        }
        worker = Executors.newSingleThreadExecutor();
        startNavigation();
        if (!muted) initializeSpeech();
        publish("Attente du GPS", null, null);
        main.postDelayed(gpsTimeout, 15000);
        if (latestFix != null && System.currentTimeMillis() - latestFix.getTime() <= 8000) receive(latestFix);
        changed.run();
    }

    void next() {
        if (!canContinue()) return;
        Stage stage = remaining.remove();
        target = stage.station();
        resetLeg();
        usePlannedSteps(stage.steps());
        if (!navigating) startNavigation(); // V0.54 : nouvelle étape après une recharge
        publish("Attente du GPS", null, null);
        changed.run();
    }

    private void usePlannedSteps(JSONArray steps) {
        if (steps == null || steps.length() == 0) return;
        try {
            route = GuidanceRoute.parseSteps(steps);
            map.setGuidanceRoute(route.geometry().toString());
        } catch (Exception invalidSteps) {
            android.util.Log.w("SpiritGuidance", "Étapes planifiées inexploitables");
        }
    }

    void toggleVoice() {
        muted = !muted;
        if (muted && speech != null) speech.stop();
        if (!muted && speech == null) initializeSpeech();
        else if (!muted) say("Voix activée");
        changed.run();
    }

    private void initializeSpeech() {
        int session = generation;
        String engine = voicePrefs(context).getString("engine", null);
        speech = new TextToSpeech(context, status -> context.getMainExecutor().execute(() -> {
            if (status != TextToSpeech.SUCCESS) android.util.Log.w("SpiritVoice", "Synthèse refusée, statut=" + status);
            if (!active() || generation != session || speech == null || status != TextToSpeech.SUCCESS) return;
            int language = speech.setLanguage(Locale.FRANCE);
            if (language < TextToSpeech.LANG_AVAILABLE) language = speech.setLanguage(Locale.FRENCH);
            voiceReady = language >= TextToSpeech.LANG_AVAILABLE;
            // Thor Voix : la voix choisie, ou la meilleure voix française hors ligne du moteur.
            android.speech.tts.Voice voice = bestFrenchVoice(speech, voicePrefs(context).getString("voice", null));
            if (voice != null) {
                speech.setVoice(voice);
                voiceReady = true;
            }
            android.util.Log.i("SpiritVoice", "Synthèse prête, langue=" + language + " moteur=" + speech.getDefaultEngine() +
                " voix=" + (voice == null ? "défaut" : voice.getName() + " q" + voice.getQuality()) + " niveau=" + level());
            speech.setAudioAttributes(speechAttributes());
            speech.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String id) { context.getMainExecutor().execute(() -> duck(true)); }
                @Override public void onDone(String id) { context.getMainExecutor().execute(() -> duck(false)); }
                @Override public void onStop(String id, boolean interrupted) {
                    context.getMainExecutor().execute(() -> duck(false));
                }
                @Override public void onError(String id) {
                    android.util.Log.w("SpiritVoice", "Erreur de synthèse : " + id);
                    context.getMainExecutor().execute(() -> duck(false));
                }
            });
            if (voiceReady) say("Guidage vocal activé");
            else android.util.Log.w("SpiritVoice", "Voix française indisponible dans le moteur de synthèse");
        }), engine == null || engine.isBlank() ? null : engine);
    }

    void startTracking() {
        tracking = true;
        try {
            sensors = context.getCarService(CarHardwareManager.class).getCarSensors();
            // V0.50 : rythme le plus rapide proposé par l'hôte (carte plus fluide).
            sensors.addCarHardwareLocationListener(CarSensors.UPDATE_RATE_FASTEST, context.getMainExecutor(), fixes);
        } catch (RuntimeException unavailable) {
            android.util.Log.w("SpiritGuidance", "Abonnement GPS SYNC indisponible");
        }
        startPhoneGps();
    }

    void stopTracking() {
        tracking = false;
        stop();
        if (phoneGps != null) {
            phoneGps.removeUpdates(phoneFixes);
            phoneGps = null;
        }
        lastHostFix = -6000;
        lastPhoneGpsFix = -6000;
        latestFix = null;
        loggedSource = null;
        if (sensors != null) {
            try { sensors.removeCarHardwareLocationListener(fixes); }
            catch (RuntimeException ignored) { }
            sensors = null;
        }
        map.showPosition(null, null);
    }

    private boolean hasPreciseLocation() {
        return context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private void startPhoneGps() {
        if (!hasPreciseLocation()) {
            android.util.Log.i("SpiritGuidance", "Position exacte Android non autorisée");
            return;
        }
        phoneGps = context.getSystemService(LocationManager.class);
        if (phoneGps == null) return;
        subscribePhoneProvider(LocationManager.GPS_PROVIDER);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && phoneGps.hasProvider(LocationManager.FUSED_PROVIDER)) {
            subscribePhoneProvider(LocationManager.FUSED_PROVIDER);
        }
    }

    private void subscribePhoneProvider(String provider) {
        try {
            phoneGps.requestLocationUpdates(provider, 1000, 0, phoneFixes, Looper.getMainLooper());
            if (phoneGps.isProviderEnabled(provider) && latestFix == null) {
                Location recent = phoneGps.getLastKnownLocation(provider);
                if (usable(recent) && recent.hasAccuracy() &&
                        System.currentTimeMillis() - recent.getTime() <= 8000) receive(recent);
            }
        } catch (RuntimeException unavailable) {
            android.util.Log.w("SpiritGuidance", "Source de position indisponible : " + provider, unavailable);
        }
    }

    private void receivePhoneFix(Location position) {
        if (!tracking || !usable(position)) return;
        long now = SystemClock.elapsedRealtime();
        if (LocationManager.GPS_PROVIDER.equals(position.getProvider())) lastPhoneGpsFix = now;
        else if (!position.hasAccuracy() || now - lastPhoneGpsFix <= 5000) return;
        if (now - lastHostFix > 5000) receive(position);
    }

    private void showGpsUnavailable() {
        if (!active() || arrived) return;
        boolean precise = hasPreciseLocation();
        android.util.Log.w("SpiritGuidance", "Aucune position récente en guidage, autorisation précise=" + precise);
        publish(precise ? "GPS indisponible · Vérifie la localisation du téléphone" :
            "GPS indisponible · Autorise la position exacte d’AARE Spirit", null, null);
    }

    private static boolean usable(Location position) {
        if (position == null || (position.hasAccuracy() && position.getAccuracy() > 75)) return false;
        long age = System.currentTimeMillis() - position.getTime();
        return age >= -5000 && age <= 25000;
    }

    private void receiveHostFix(CarHardwareLocation reading) {
        CarValue<Location> fix = reading.getLocation();
        if (!tracking || fix.getStatus() != CarValue.STATUS_SUCCESS || !usable(fix.getValue())) return;
        lastHostFix = SystemClock.elapsedRealtime();
        receive(fix.getValue());
    }

    private void receive(Location position) {
        if (!tracking || !usable(position)) return;
        latestFix = position;
        if (!java.util.Objects.equals(loggedSource, position.getProvider())) {
            loggedSource = position.getProvider();
            android.util.Log.i("SpiritGuidance", "Source de position active : " + loggedSource);
        }
        GuidanceRoute.Point point = new GuidanceRoute.Point(position.getLongitude(), position.getLatitude());
        if (!active()) {
            Float bearing = position.hasBearing() && Float.isFinite(position.getBearing()) &&
                position.hasSpeed() && position.getSpeed() >= 1.5f ? position.getBearing() : null;
            map.showPosition(point, bearing, position.hasSpeed() && Float.isFinite(position.getSpeed()) ?
                (double) position.getSpeed() * 3.6 : null);
            return;
        }
        if (arrived) return;
        main.removeCallbacks(gpsTimeout);
        main.postDelayed(gpsTimeout, 15000);
        speedKmh = position.hasSpeed() && Float.isFinite(position.getSpeed()) ?
            (double) position.getSpeed() * 3.6 : null;
        if (route == null) {
            requestRoute(point);
            return;
        }
        GuidanceRoute.Match match = route.match(point, progress);
        double accuracy = position.hasAccuracy() ? position.getAccuracy() : 35;
        if (match.gap() > Math.max(50, accuracy * 2)) {
            if (++offRoute >= 2 || (accuracy <= 25 && match.gap() >= 100)) requestRoute(point);
            return;
        }
        offRoute = 0;
        progress = Math.max(progress, match.along());
        double distance = Math.max(0, route.length() - progress);
        if (distance <= 30 && GuidanceRoute.meters(point,
                new GuidanceRoute.Point(target.longitude(), target.latitude())) <= 55) {
            arrived = true;
            say("Vous êtes arrivé. " + target.name());
            if (remaining.isEmpty()) {
                finishTrip(true);
                map.showPosition(point, null);
            } else {
                publish("Arrêt atteint · Reprendre après la recharge", point, 0.0);
            }
            changed.run();
            return;
        }
        String instruction = "Continuez sur le trajet";
        maneuver = null;
        nextTurn = null;
        for (int index = 0; index < route.turns().size(); index++) {
            GuidanceRoute.Turn turn = route.turns().get(index);
            double until = turn.at() - progress;
            if (until < -12) continue;
            long meters = Math.max(0, Math.round(until / 10) * 10);
            instruction = distanceText(meters) + " · " + turn.text();
            maneuver = maneuverJson(turn, meters);
            nextTurn = turn;
            nextUntil = until;
            announce(index, turn, until);
            break;
        }
        publish(instruction, point, distance);
        checkTraffic(point, distance);
    }

    private void checkTraffic(GuidanceRoute.Point point, double distance) {
        long now = SystemClock.elapsedRealtime();
        String key = net.prototux.aare.BuildConfig.TOMTOM_KEY;
        if (checkingTraffic || loading || worker == null || distance < 2000 || key.isBlank() ||
                (lastTrafficCheck != 0 && now - lastTrafficCheck < 120000)) return;
        lastTrafficCheck = now;
        checkingTraffic = true;
        GuidanceRoute reference = route;
        double along = progress;
        int session = generation;
        java.util.concurrent.CompletableFuture.runAsync(() -> {
            TrafficDetour.Offer offer = null;
            try { offer = TrafficDetour.check(reference, along, point, key); }
            catch (Exception failure) { android.util.Log.i("SpiritDetour", "Vérification trafic indisponible"); }
            TrafficDetour.Offer result = offer;
            context.getMainExecutor().execute(() -> {
                if (generation != session) return;
                checkingTraffic = false;
                if (route != reference || arrived || loading) return;
                checkedTrafficRoute = reference;
                trafficOrigin = point;
                trafficCheckedAt = SystemClock.elapsedRealtime();
                trafficOffer = result;
                if (result == null) {
                    trafficAnnounced = false;
                } else {
                    android.util.Log.i("SpiritDetour", "Retard=" + result.delaySeconds() + " s, gain=" + result.savedSeconds() + " s");
                    if (!trafficAnnounced) {
                        trafficAnnounced = true;
                        if (!LEVEL_QUIET.equals(level())) sayAfter("Ralentissement sur votre trajet. Environ " +
                            Math.round(result.delaySeconds() / 60.0) + " minutes de retard." +
                            (detourAvailable() ? " Une déviation est proposée." : ""));
                    }
                }
                map.showTraffic(trafficMessage());
                changed.run();
            });
        });
    }

    private boolean freshTraffic() {
        return trafficOffer != null && route == checkedTrafficRoute && !arrived && !loading &&
            SystemClock.elapsedRealtime() - trafficCheckedAt < 150000;
    }

    String trafficMessage() {
        if (!freshTraffic()) return "";
        long delay = Math.round(trafficOffer.delaySeconds() / 60.0);
        return "Trafic · +" + delay + " min" + (detourAvailable() ?
            " · détour : " + Math.round(trafficOffer.savedSeconds() / 60.0) + " min gagnées" : "");
    }

    boolean detourAvailable() {
        Location fix = currentFix();
        CarStation.VehicleBattery battery = CarStation.recentVehicleBattery();
        if (!freshTraffic() || fix == null || !TrafficDetour.enoughBattery(trafficOffer,
                battery == null ? null : battery.percent(), !remaining.isEmpty())) return false;
        var point = new GuidanceRoute.Point(fix.getLongitude(), fix.getLatitude());
        return GuidanceRoute.meters(trafficOrigin, point) <= 900 && trafficOffer.route().match(point, 0).gap() <= 65;
    }

    void acceptDetour() {
        if (!detourAvailable()) return;
        route = trafficOffer.route();
        trafficOffer = null;
        progress = 0;
        offRoute = 0;
        spokenTurn = -1;
        spokenTier = -1;
        chainedTurn = -1;
        maneuver = null;
        map.setGuidanceRoute(route.geometry().toString());
        receive(latestFix);
        changed.run();
    }

    private void requestRoute(GuidanceRoute.Point point) {
        long now = SystemClock.elapsedRealtime();
        if (loading || (lastRequest != 0 && now - lastRequest < 5000)) return;
        lastRequest = now;
        loading = true;
        int session = generation;
        CarStation destination = target;
        publish(route == null ? "Calcul du guidage" : "Recalcul de l’itinéraire", point, null);
        worker.execute(() -> {
            GuidanceRoute next;
            try { next = GuidanceRoute.load(point, destination); }
            catch (Exception unavailable) {
                // Never log the request URL, which contains current coordinates.
                android.util.Log.w("SpiritGuidance", "Calcul routier refusé ou indisponible : " +
                    unavailable.getClass().getSimpleName());
                next = null;
            }
            GuidanceRoute calculated = next;
            context.getMainExecutor().execute(() -> {
                if (generation != session || target != destination) return;
                loading = false;
                android.util.Log.i("SpiritGuidance", "Recalcul en " + (SystemClock.elapsedRealtime() - now) +
                    " ms, résultat=" + (calculated != null));
                if (calculated == null) {
                    publish("Calcul indisponible · nouvel essai automatique", point, null);
                    return;
                }
                route = calculated;
                lastRequest = 0;
                progress = 0;
                offRoute = 0;
                spokenTurn = -1;
                spokenTier = -1;
                chainedTurn = -1;
                map.setGuidanceRoute(route.geometry().toString());
                publish("Suivez le tracé", point, route.length());
            });
        });
    }

    private void publish(String message, GuidanceRoute.Point point, Double distance) {
        Float battery = CarStation.vehicleBattery == null ? null : CarStation.vehicleBattery.percent();
        Double estimate = distance == null || battery == null ? null : battery - distance / 3500;
        if (!arrived && estimate != null && estimate < 10) {
            if (!lowBattery) say("Batterie faible à l’arrivée. Replanifiez une recharge à l’arrêt.");
            if (!lowBattery) {
                lowBattery = true;
                changed.run();
            }
            message += " · Réserve faible";
        } else if (lowBattery) {
            lowBattery = false;
            changed.run();
        }
        JSONObject card = maneuver;
        if (card != null && route != null && distance != null) {
            try {
                long arrival = System.currentTimeMillis() + Math.round(route.remainingSeconds(progress) * 1000);
                card.put("eta", new java.text.SimpleDateFormat("HH:mm", Locale.FRANCE).format(new java.util.Date(arrival)));
            } catch (org.json.JSONException ignored) { }
        }
        map.showManeuver(arrived || card == null ? "null" : card.toString());
        sendTrip(distance);
        map.showGuidance(message, target.name(), point, distance, estimate, speedKmh);
        map.showTraffic(trafficMessage());
        if (!arrived && route != null) map.haloState(this::announceHalo);
        if (!arrived) map.speedState(this::announceSpeed);
    }

    /** Thor Limites : rappel « Limite 80. » une fois par dépassement (> limite + 5 km/h pendant 2 positions).
     *  Repart à zéro dès qu'on repasse sous la limite ; une nouvelle limite est rappelée. Rien en mode discret. */
    private void announceSpeed(String json) {
        if (json == null || "null".equals(json)) { overCount = 0; return; }
        try {
            JSONObject state = new JSONObject(json);
            int limit = state.getInt("limit");
            int over = state.getInt("over");
            if (over <= 0) spokenLimit = -1;
            if (over <= 5) { overCount = 0; return; }
            if (++overCount < 2 || limit == spokenLimit) return;
            spokenLimit = limit;
            android.util.Log.i("SpiritVoice", "Dépassement : " + state.optInt("speed") + " pour " + limit);
            if (!LEVEL_QUIET.equals(level())) sayAfter("Limite " + limit + ".");
        } catch (org.json.JSONException ignored) { }
    }

    /** Annonce une seule fois l'entrée dans chaque zone Halo Spirit (jamais en Suisse : la carte n'en affiche pas). */
    private void announceHalo(String json) {
        if (json == null || "null".equals(json)) { spokenHalo = Double.NaN; return; }
        try {
            JSONObject halo = new JSONObject(json);
            double id = halo.getDouble("id");
            if (id == spokenHalo) return;
            spokenHalo = id;
            double km = halo.optDouble("km", 4);
            long whole = (long) Math.ceil(km);
            String distance = km < 1 ? Math.max(100, Math.round(km * 10) * 100) + " mètres"
                : whole == 1 ? "1 kilomètre" : whole + " kilomètres";
            if (!LEVEL_QUIET.equals(level())) sayAfter("Halo Spirit sur " + distance + ".");
        } catch (org.json.JSONException ignored) { }
    }

    private void say(String text) {
        if (voiceReady && !muted && speech != null) {
            android.util.Log.i("SpiritVoice", "Annonce : " + text);
            speech.setAudioAttributes(speechAttributes());
            int result = speech.speak(text, TextToSpeech.QUEUE_FLUSH, null, "spirit-guidance");
            if (result != TextToSpeech.SUCCESS) android.util.Log.w("SpiritVoice", "Annonce refusée : " + result);
        }
    }

    private static AudioAttributes speechAttributes() {
        int usage = net.prototux.aare.car.CarSession.hasSpiritGuidanceCapture() ?
            AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE : AudioAttributes.USAGE_MEDIA;
        return new AudioAttributes.Builder().setUsage(usage)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build();
    }

    /** Baisse la musique (Spotify, YouTube Music…) pendant une annonce, puis la rétablit. */
    private void duck(boolean start) {
        AudioManager audio = context.getSystemService(AudioManager.class);
        if (audio == null) return;
        if (start) {
            if (speaking++ > 0) return;
            focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(speechAttributes()).build();
            int result = audio.requestAudioFocus(focus);
            android.util.Log.i("SpiritVoice", "Focus annonce=" + result + " usage=" + focus.getAudioAttributes().getUsage());
        } else {
            speaking = Math.max(0, speaking - 1);
            if (speaking == 0 && focus != null) { audio.abandonAudioFocusRequest(focus); focus = null; }
        }
    }

    /* ---------- Annonces de manœuvre (V0.39) ---------- */

    /**
     * Paliers d'annonce en mètres : longs sur voie rapide ou échangeur, courts en ville.
     * Thor Voix : Normal garde deux annonces sur autoroute et une en ville ; Discret une seule partout.
     */
    private long[] tiers(GuidanceRoute.Turn turn) {
        double kmh = speedKmh == null ? 0 : speedKmh;
        boolean fast = kmh >= 80 || turn.major();
        switch (level()) {
            case LEVEL_FULL:
                if ("merge".equals(turn.type())) return new long[] {300, 60};
                if (fast) return new long[] {2000, 1000, 400, 60};
                if (kmh >= 45) return new long[] {600, 200, 40};
                return new long[] {300, 80, 25};
            case LEVEL_QUIET:
                if ("merge".equals(turn.type())) return new long[0];
                if (fast) return new long[] {800};
                return new long[] {kmh >= 45 ? 250 : 120};
            default:
                if ("merge".equals(turn.type())) return new long[] {250};
                if (fast) return new long[] {2000, 500};
                return new long[] {kmh >= 45 ? 300 : 150};
        }
    }

    /** Thor Voix : consignes sans intérêt à voix haute hors mode Complet (« Continuez », sortie de rond-point). */
    private boolean silent(GuidanceRoute.Turn turn) {
        if (LEVEL_FULL.equals(level())) return false;
        String text = turn.text();
        if (text.startsWith("Continuez")) return true;
        return LEVEL_QUIET.equals(level()) && text.startsWith("Sortez du rond-point");
    }

    /** Distance à partir de laquelle la carte de virage s'agrandit (et Spirit se masque). */
    private long expandAt(GuidanceRoute.Turn turn) {
        double kmh = speedKmh == null ? 0 : speedKmh;
        return kmh >= 80 || turn.major() ? 1500 : 300;
    }

    private void announce(int index, GuidanceRoute.Turn turn, double until) {
        if (!voiceReady || muted) return;
        if (index == chainedTurn) return; // déjà dite avec la précédente (« … puis … »)
        if (index != spokenTurn) { spokenTurn = index; spokenTier = -1; }
        if (silent(turn)) { legAnnounced = true; return; }
        boolean full = LEVEL_FULL.equals(level());
        boolean quiet = LEVEL_QUIET.equals(level());
        long[] tiers = tiers(turn);
        int tier = -1;
        for (int i = 0; i < tiers.length; i++) if (until <= tiers[i]) tier = i;
        if (tier < 0) {
            // V0.53 : première consigne dite tout de suite (Complet et Normal ; Discret attend le virage).
            if (!legAnnounced && !quiet) {
                legAnnounced = true;
                sayAfter("Dans " + spokenDistance(until) + ", " + spokenAction(turn, false, level())); // sans couper « Guidage vocal activé »
            }
            return;
        }
        legAnnounced = true;
        if (tier <= spokenTier) return;
        spokenTier = tier;
        boolean last = tier == tiers.length - 1;
        // « Maintenant » seulement en Complet (dernier palier très court) ; sinon toujours une distance.
        String lead = full && last ? "Maintenant, " : "Dans " + spokenDistance(until) + ", ";
        String text = lead + spokenAction(turn, full && last, level());
        // Manœuvres rapprochées (moins de 150 m) : on les enchaîne au dernier palier (« … puis à gauche »).
        if (last && !full && route != null && index + 1 < route.turns().size()) {
            GuidanceRoute.Turn next = route.turns().get(index + 1);
            if (next.at() - turn.at() < 150 && !silent(next)) {
                text = text.replaceFirst("\\.\\s*$", "") + ", puis " + shortAction(next) + ".";
                chainedTurn = index + 1;
            }
        }
        say(text);
    }

    /** « tournez à gauche » sans nom de rue ni direction, pour l'enchaînement « puis … ». */
    private static String shortAction(GuidanceRoute.Turn turn) {
        String text = turn.text().replaceFirst(" vers .*$", "");
        return Character.toLowerCase(text.charAt(0)) + text.substring(1);
    }

    private static String spokenDistance(double meters) {
        if (meters >= 950) {
            long km = Math.round(meters / 1000);
            return km <= 1 ? "1 kilomètre" : km + " kilomètres";
        }
        return Math.max(50, Math.round(meters / 50) * 50) + " mètres";
    }

    private static String distanceText(long meters) {
        return meters >= 1000 ? String.format(Locale.FRANCE, "%.1f km", meters / 1000.0) : meters + " m";
    }

    /**
     * « prenez la sortie 16, direction Genève. Restez sur les deux voies de droite. »
     * Thor Voix : Normal garde la direction et les voies sur voie rapide ; Discret ne garde que l'action
     * (et le numéro de sortie), sans nom de rue ni voies.
     */
    private static String spokenAction(GuidanceRoute.Turn turn, boolean now, String level) {
        boolean quiet = LEVEL_QUIET.equals(level);
        boolean full = LEVEL_FULL.equals(level);
        String text = quiet ? turn.text().replaceFirst(" vers .*$", "") : turn.text();
        String action = Character.toLowerCase(text.charAt(0)) + text.substring(1);
        String exit = turn.exit().split(";")[0].trim();
        if (!exit.isEmpty() && "off ramp".equals(turn.type()))
            action = action.replaceFirst("prenez la sortie", "prenez la sortie " + exit);
        String direction = quiet ? "" : firstDestination(turn.destinations());
        if (!direction.isBlank() && !action.contains(direction) && (full || turn.major())) action += ", direction " + direction;
        String lanes = now || quiet || (!full && !turn.major()) ? "" : lanePhrase(turn.lanes());
        return action + "." + (lanes.isEmpty() ? "" : " " + lanes);
    }

    /** OSRM « A 40: Genève, Annemasse » → « Genève ». */
    private static String firstDestination(String destinations) {
        if (destinations == null || destinations.isBlank()) return "";
        String text = destinations.contains(":") ? destinations.substring(destinations.indexOf(':') + 1) : destinations;
        // On saute les numéros de route (« A 40 - A 41 ») : on annonce une ville.
        for (String part : text.split(",")) {
            String name = part.trim();
            if (!name.isEmpty() && !name.matches("^[ADNEMR] ?\\d+.*")) return name;
        }
        return "";
    }

    /** Voies valides : « Placez-vous sur la voie de droite » / « les deux voies de gauche » ; vide si toutes valides. */
    static String lanePhrase(JSONArray lanes) {
        if (lanes == null || lanes.length() < 2) return "";
        int n = lanes.length();
        int first = -1, last = -1, count = 0;
        for (int i = 0; i < n; i++) {
            JSONObject lane = lanes.optJSONObject(i);
            if (lane != null && lane.optBoolean("valid")) { if (first < 0) first = i; last = i; count++; }
        }
        if (count == 0 || count == n || last - first + 1 != count) return "";
        String number = count == 1 ? "la voie" : count == 2 ? "les deux voies" : "les " + count + " voies";
        String side = last == n - 1 ? " de droite" : first == 0 ? " de gauche" : " du milieu";
        return "Placez-vous sur " + number + side + ".";
    }

    /** Données de la prochaine manœuvre pour la carte de virage (car-map.js : spiritManeuver). */
    private JSONObject maneuverJson(GuidanceRoute.Turn turn, long meters) {
        JSONObject card = new JSONObject();
        try {
            card.put("meters", meters);
            card.put("at", turn.at());
            card.put("type", turn.type());
            card.put("modifier", turn.modifier());
            card.put("text", turn.text());
            card.put("exit", turn.exit().split(";")[0]);
            card.put("ref", turn.ref());
            card.put("destinations", turn.destinations());
            card.put("expand", meters <= expandAt(turn) && (turn.major() || turn.lanes() != null));
            if (turn.lanes() != null) card.put("lanes", turn.lanes());
        } catch (org.json.JSONException ignored) { }
        return card;
    }

    /** Comme say(), mais sans couper une consigne de virage en cours. */
    private void sayAfter(String text) {
        if (voiceReady && !muted && speech != null) {
            android.util.Log.i("SpiritVoice", "Annonce : " + text);
            speech.setAudioAttributes(speechAttributes());
            int result = speech.speak(text, TextToSpeech.QUEUE_ADD, null, "spirit-halo");
            if (result != TextToSpeech.SUCCESS) android.util.Log.w("SpiritVoice", "Annonce refusée : " + result);
        }
    }

    private void resetLeg() {
        trafficOffer = null;
        checkingTraffic = false;
        trafficAnnounced = false;
        lastTrafficCheck = 0;
        map.showTraffic("");
        spokenHalo = Double.NaN;
        spokenLimit = -1;
        overCount = 0;
        speedKmh = null;
        arrived = false;
        loading = false;
        route = null;
        lastRequest = 0;
        progress = 0;
        offRoute = 0;
        spokenTurn = -1;
        spokenTier = -1;
        legAnnounced = false;
        chainedTurn = -1;
        maneuver = null;
        lowBattery = false;
        map.setGuidanceRoute("null");
    }

    /* ---------- V0.54 : trajet vers la voiture (combiné, tableau de bord AARE) ---------- */

    private void startNavigation() {
        try {
            if (navigation == null) {
                navigation = context.getCarService(NavigationManager.class);
                navigation.setNavigationManagerCallback(context.getMainExecutor(), new NavigationManagerCallback() {
                    @Override public void onStopNavigation() {
                        // La voiture ou l'hôte arrête le guidage (autre app de navigation, bouton du SYNC).
                        navigating = false;
                        finishTrip(false);
                        changed.run();
                    }
                });
            }
            navigation.navigationStarted();
            navigating = true;
            navigation.updateTrip(SpiritTrip.loading());
        } catch (RuntimeException unavailable) {
            navigating = false;
            android.util.Log.w("SpiritTrip", "Guidage vers la voiture indisponible", unavailable);
        }
    }

    private void sendTrip(Double distance) {
        if (!navigating || navigation == null) return;
        try {
            if (arrived) {
                navigation.navigationEnded();
                navigating = false;
            } else if (route == null || distance == null || nextTurn == null) {
                navigation.updateTrip(SpiritTrip.loading());
            } else {
                navigation.updateTrip(SpiritTrip.build(context, nextTurn, nextUntil, distance,
                    route.remainingSeconds(progress), target.name()));
            }
        } catch (RuntimeException failure) {
            android.util.Log.w("SpiritTrip", "Trajet non transmis", failure);
        }
    }

    private void endNavigation() {
        if (!navigating || navigation == null) return;
        navigating = false;
        try { navigation.navigationEnded(); }
        catch (RuntimeException ignored) { }
    }

    void finishTrip(boolean keepArrivalVoice) {
        CarStation.clear();
        stop(keepArrivalVoice);
        map.refresh();
    }

    void stop() { stop(false); }

    private void stop(boolean keepArrivalVoice) {
        generation++;
        endNavigation();
        main.removeCallbacks(gpsTimeout);
        target = null;
        remaining.clear();
        resetLeg();
        if (worker != null) { worker.shutdownNow(); worker = null; }
        if (speech != null) {
            TextToSpeech engine = speech;
            speech = null;
            if (keepArrivalVoice) main.postDelayed(engine::shutdown, 8000);
            else { engine.stop(); engine.shutdown(); }
        }
        voiceReady = false;
        speaking = 1;
        duck(false);
        map.clearGuidance();
    }
}
