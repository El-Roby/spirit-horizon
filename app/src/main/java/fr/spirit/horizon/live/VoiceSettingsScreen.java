package fr.spirit.horizon.live;

import android.speech.tts.TextToSpeech;
import android.speech.tts.Voice;
import androidx.annotation.NonNull;
import androidx.car.app.CarContext;
import androidx.car.app.Screen;
import androidx.car.app.model.Action;
import androidx.car.app.model.ItemList;
import androidx.car.app.model.ListTemplate;
import androidx.car.app.model.Row;
import androidx.car.app.model.SectionedItemList;
import androidx.car.app.model.Template;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Thor Voix : réglages de la voix de guidage sur l'écran de la voiture.
 * Bavardage (Complet / Normal / Discret), moteur de synthèse du téléphone (Samsung, Google…) et voix
 * française. Tout est enregistré dans les préférences « spirit_voice » et appliqué tout de suite.
 */
final class VoiceSettingsScreen extends Screen {
    private final CarGuidance guidance;
    private TextToSpeech probe;
    private final List<Voice> voices = new ArrayList<>();
    private List<TextToSpeech.EngineInfo> engines = new ArrayList<>();
    private boolean loading = true;

    VoiceSettingsScreen(CarContext context, CarGuidance guidance) {
        super(context);
        this.guidance = guidance;
        loadVoices();
        getLifecycle().addObserver(new DefaultLifecycleObserver() {
            @Override public void onDestroy(@NonNull LifecycleOwner owner) { shutdownProbe(); }
        });
    }

    private void loadVoices() {
        shutdownProbe();
        loading = true;
        String engine = CarGuidance.voicePrefs(getCarContext()).getString("engine", null);
        TextToSpeech[] holder = new TextToSpeech[1];
        holder[0] = new TextToSpeech(getCarContext(), status -> getCarContext().getMainExecutor().execute(() -> {
            if (holder[0] != probe) return;
            voices.clear();
            engines = new ArrayList<>();
            if (status == TextToSpeech.SUCCESS) {
                try {
                    engines = probe.getEngines();
                    if (probe.getVoices() != null) for (Voice voice : probe.getVoices()) {
                        if (voice.getLocale() == null || !"fr".equals(voice.getLocale().getLanguage())) continue;
                        if (voice.getFeatures() != null && voice.getFeatures().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)) continue;
                        voices.add(voice);
                    }
                } catch (RuntimeException ignored) { }
            }
            voices.sort(Comparator.comparing((Voice v) -> v.isNetworkConnectionRequired())
                .thenComparing(v -> -v.getQuality()).thenComparing(Voice::getName));
            while (voices.size() > 5) voices.remove(voices.size() - 1); // la liste de la voiture reste courte
            loading = false;
            invalidate();
        }), engine == null || engine.isBlank() ? null : engine);
        probe = holder[0];
    }

    private void shutdownProbe() {
        if (probe != null) { probe.shutdown(); probe = null; }
    }

    @Override public @NonNull Template onGetTemplate() {
        ListTemplate.Builder template = new ListTemplate.Builder().setTitle("Voix du guidage").setHeaderAction(Action.BACK);
        String level = guidance.level();
        ItemList.Builder levels = new ItemList.Builder();
        addLevel(levels, level, CarGuidance.LEVEL_FULL, "Complet", "Toutes les annonces, comme avant");
        addLevel(levels, level, CarGuidance.LEVEL_NORMAL, "Normal", "2 annonces sur autoroute, 1 en ville");
        addLevel(levels, level, CarGuidance.LEVEL_QUIET, "Discret", "1 annonce par manœuvre, sans nom de rue");
        template.addSectionedList(SectionedItemList.create(levels.build(), "Bavardage"));
        if (loading) return template.build();

        android.content.SharedPreferences prefs = CarGuidance.voicePrefs(getCarContext());
        String engine = prefs.getString("engine", probe == null ? "" : probe.getDefaultEngine());
        if (engines.size() > 1) {
            ItemList.Builder engineRows = new ItemList.Builder();
            for (TextToSpeech.EngineInfo info : engines) {
                boolean chosen = info.name.equals(engine) || (engine == null || engine.isBlank()) && probe != null && info.name.equals(probe.getDefaultEngine());
                engineRows.addItem(new Row.Builder().setTitle((chosen ? "✓ " : "") + info.label)
                    .setOnClickListener(() -> {
                        prefs.edit().putString("engine", info.name).remove("voice").apply();
                        guidance.reloadVoice();
                        loadVoices();
                        invalidate();
                    }).build());
            }
            template.addSectionedList(SectionedItemList.create(engineRows.build(), "Moteur"));
        }
        ItemList.Builder voiceRows = new ItemList.Builder().setNoItemsMessage("Aucune voix française installée");
        String wanted = prefs.getString("voice", null);
        Voice automatic = probe == null ? null : CarGuidance.bestFrenchVoice(probe, null);
        int index = 1;
        for (Voice voice : voices) {
            boolean chosen = wanted != null ? wanted.equals(voice.getName()) : automatic != null && automatic.getName().equals(voice.getName());
            String detail = (voice.isNetworkConnectionRequired() ? "En ligne" : "Hors ligne") + " · qualité " + voice.getQuality() +
                ("FR".equals(voice.getLocale().getCountry()) ? "" : " · " + voice.getLocale().getDisplayCountry());
            voiceRows.addItem(new Row.Builder().setTitle((chosen ? "✓ " : "") + "Voix " + index++)
                .addText(detail)
                .setOnClickListener(() -> {
                    prefs.edit().putString("voice", voice.getName()).apply();
                    guidance.reloadVoice();
                    if (probe != null) {
                        probe.setVoice(voice);
                        probe.speak("Dans 500 mètres, prenez la sortie 15, direction Bonneville.", TextToSpeech.QUEUE_FLUSH, null, "spirit-essai");
                    }
                    invalidate();
                }).build());
        }
        template.addSectionedList(SectionedItemList.create(voiceRows.build(), "Voix (appuie pour écouter)"));
        return template.build();
    }

    private void addLevel(ItemList.Builder rows, String current, String value, String title, String detail) {
        rows.addItem(new Row.Builder().setTitle((value.equals(current) ? "✓ " : "") + title).addText(detail)
            .setOnClickListener(() -> { guidance.setLevel(value); invalidate(); }).build());
    }
}
