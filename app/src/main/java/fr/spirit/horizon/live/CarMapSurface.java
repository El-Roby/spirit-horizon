package fr.spirit.horizon.live;

import android.app.Presentation;
import android.content.Context;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.util.Log;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import androidx.annotation.NonNull;
import androidx.car.app.SurfaceCallback;
import androidx.car.app.SurfaceContainer;

final class CarMapSurface implements SurfaceCallback {
    private static final String PAGE = "file:///android_asset/car-map.html";
    private final Context context;
    private VirtualDisplay display;
    private Presentation presentation;
    private WebView view;
    private boolean ready;
    private String lastPlan;
    private String tollPlan;
    private String tollLabel;
    private final java.util.concurrent.ThreadPoolExecutor tollWorker =
        (java.util.concurrent.ThreadPoolExecutor) java.util.concurrent.Executors.newFixedThreadPool(1);
    private Float vehicleBattery;
    private String guidanceRoute = "null";
    private String guidanceState = "null";
    private boolean overview;
    private String maneuverState = "null";
    private Rect stableArea = new Rect();

    CarMapSurface(Context context) {
        this.context = context;
        tollWorker.setKeepAliveTime(10, java.util.concurrent.TimeUnit.SECONDS);
        tollWorker.allowCoreThreadTimeOut(true);
    }

    @Override public void onSurfaceAvailable(@NonNull SurfaceContainer surface) {
        close();
        if (surface.getSurface() == null || surface.getWidth() < 1 || surface.getHeight() < 1 ||
                surface.getDpi() < 1) return;
        try {
            display = context.getSystemService(DisplayManager.class).createVirtualDisplay(
                "Spirit Horizon", surface.getWidth(), surface.getHeight(), surface.getDpi(),
                surface.getSurface(), DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY);
            if (display == null) return;
            presentation = new Presentation(context, display.getDisplay());
            view = new WebView(presentation.getContext());
            view.getSettings().setJavaScriptEnabled(true);
            view.getSettings().setAllowFileAccess(false);
            view.getSettings().setAllowContentAccess(false);
            view.setWebViewClient(new WebViewClient() {
                @Override public boolean shouldOverrideUrlLoading(WebView page, WebResourceRequest request) {
                    return request.isForMainFrame() && !PAGE.equals(request.getUrl().toString());
                }

                @Override public void onPageFinished(WebView page, String url) {
                    if (page != view || !PAGE.equals(url)) return;
                    ready = true;
                    // Thor Trafic : trafic et incidents TomTom sur la carte (clé de l'APK ; vide = rien).
                    page.evaluateJavascript("window.spiritTraffic?.(" +
                        org.json.JSONObject.quote(net.prototux.aare.BuildConfig.TOMTOM_KEY) + ")", null);
                    updatePadding();
                    refresh();
                    restoreGuidance();
                    page.evaluateJavascript("[innerWidth,innerHeight,devicePixelRatio]", dimensions -> {
                        if (page == view) Log.i("SpiritCarMap", "WebView CSS [largeur,hauteur,densité]=" + dimensions);
                    });
                }
            });
            presentation.setContentView(view);
            presentation.show();
            view.loadUrl(PAGE);
            Log.i("SpiritCarMap", surface.getWidth() + "x" + surface.getHeight() + " dpi=" + surface.getDpi());
        } catch (RuntimeException failure) {
            Log.w("SpiritCarMap", "Surface indisponible", failure);
            close();
        }
    }

    @Override public void onStableAreaChanged(@NonNull Rect rect) {
        if (!stableArea.equals(rect)) {
            Log.i("SpiritCarMap", "Zone stable " + rect.width() + "x" + rect.height());
        }
        stableArea = new Rect(rect);
        updatePadding();
    }

    private void updatePadding() {
        run("window.spiritMapArea?.(" + stableArea.left + "," + stableArea.top + "," +
            stableArea.right + "," + stableArea.bottom + ")");
    }

    // V0.53 : un appui sur la carte réaffiche les boutons masqués (si l'hôte transmet les appuis).
    private Runnable onTap;
    void setOnTap(Runnable tap) { onTap = tap; }

    @Override public void onClick(float x, float y) {
        if (onTap != null) onTap.run();
    }

    @Override public void onScroll(float dx, float dy) {
        if (Float.isFinite(dx) && Float.isFinite(dy)) run("window.spiritPan?.(" + dx + "," + dy + ")");
    }

    @Override public void onScale(float x, float y, float factor) {
        if (Float.isFinite(factor) && factor > 0) run("window.spiritZoom?.(" + factor + ")");
    }

    void setVehicleBattery(Float percent) {
        vehicleBattery = percent;
        refresh();
    }

    void refresh() {
        String plan = CarStation.mapPlan();
        CarStation station = CarStation.current();
        boolean hasEstimate = station != null && station.kilometers() >= 0;
        String arguments = plan + "," + hasEstimate + "," + CarStation.batteryForMap() + "," + vehicleBattery;
        if (ready && !arguments.equals(lastPlan)) {
            lastPlan = arguments;
            run("window.spiritMapPlan?.(" + arguments + ")");
            refreshTolls(plan);
        }
    }

    private void refreshTolls(String plan) {
        String key = net.prototux.aare.BuildConfig.HERE_KEY;
        if (!plan.equals(tollPlan)) {
            tollPlan = plan;
            tollLabel = null;
            tollWorker.getQueue().clear();
            if (!"null".equals(plan) && !key.isBlank()) {
                tollLabel = "Calcul des péages…";
                tollWorker.execute(() -> {
                    String label = HereTolls.estimate(plan, key);
                    context.getMainExecutor().execute(() -> {
                        if (!plan.equals(tollPlan)) return;
                        tollLabel = label;
                        showTolls();
                    });
                });
            }
        }
        showTolls();
    }

    private void showTolls() {
        run("window.spiritTolls?.(" + org.json.JSONObject.quote(tollLabel == null ? "" : tollLabel) + ")");
    }

    private String trafficMessage = "";
    void showTraffic(String message) {
        if (message.equals(trafficMessage)) return;
        trafficMessage = message;
        renderTrafficMessage();
    }

    private void renderTrafficMessage() {
        run("window.spiritTrafficAlert?.(" + org.json.JSONObject.quote(trafficMessage) + ")");
    }

    void setGuidanceRoute(String geometry) {
        guidanceRoute = geometry;
        run("window.spiritGuidanceRoute?.(" + geometry + ")");
    }

    void showGuidance(String message, String target, GuidanceRoute.Point point, Double distance, Double estimate,
            Double speedKmh) {
        guidanceState = org.json.JSONObject.quote(message) + "," + org.json.JSONObject.quote(target) + "," +
            (point == null ? "null" : "[" + point.longitude() + "," + point.latitude() + "]") +
            "," + distance + "," + estimate + "," + speedKmh;
        run("window.spiritGuidance?.(" + guidanceState + ")");
    }

    /** Vue large du trajet (true) ou suivi rapproché (false) pendant le guidage. */
    /** Zoom par les boutons + / − de la barre de carte (le pincement n'arrive pas toujours de l'hôte). */
    void zoom(float factor) {
        run("window.spiritZoom?.(" + factor + ")");
    }

    void setOverview(boolean value) {
        overview = value;
        run("window.spiritView?.('" + (value ? "trajet" : "proche") + "')");
    }

    boolean overview() { return overview; }

    /** Lit l'état du Halo Spirit : JSON {"id":…,"km":…} ou "null". */
    void haloState(java.util.function.Consumer<String> callback) {
        if (ready && view != null) view.evaluateJavascript("window.spiritHaloState?.() ?? null", callback::accept);
    }

    /** Prochaine manœuvre (JSON) pour la carte de virage, ou "null". */
    void showManeuver(String json) {
        maneuverState = json == null ? "null" : json;
        run("window.spiritManeuver?.(" + maneuverState + ")");
    }

    void clearGuidance() {
        guidanceRoute = "null";
        overview = false;
        run("window.spiritView?.('proche')");
        guidanceState = "null";
        maneuverState = "null";
        restoreGuidance();
    }

    private String positionState = "null";
    void showPosition(GuidanceRoute.Point point, Float bearing) { showPosition(point, bearing, null); }

    /** Thor Limites : la vitesse (km/h) sert au panneau de limite hors guidage. */
    void showPosition(GuidanceRoute.Point point, Float bearing, Double speedKmh) {
        positionState = point == null ? "null" : "[" + point.longitude() + "," + point.latitude() + "]," + bearing;
        run("window.spiritPosition?.(" + positionState + (point == null ? "" : "," + speedKmh) + ")");
    }

    /** Thor Limites : lit {"limit":…,"speed":…,"over":…} ou "null". */
    void speedState(java.util.function.Consumer<String> callback) {
        if (ready && view != null) view.evaluateJavascript("window.spiritSpeedState?.() ?? null", callback::accept);
    }

    private void restoreGuidance() {
        renderTrafficMessage();
        run("window.spiritGuidanceRoute?.(" + guidanceRoute + ")");
        run("window.spiritManeuver?.(" + maneuverState + ")");
        run("window.spiritGuidance?.(" + guidanceState + ")");
        run("window.spiritPosition?.(" + positionState + ")");
        if (overview) run("window.spiritView?.('trajet')");
    }

    private void run(String script) {
        if (ready && view != null) view.evaluateJavascript(script, null);
    }

    @Override public void onSurfaceDestroyed(@NonNull SurfaceContainer surface) { close(); }

    void close() {
        ready = false;
        lastPlan = null;
        if (presentation != null) { presentation.dismiss(); presentation = null; }
        if (view != null) { view.destroy(); view = null; }
        if (display != null) { display.release(); display = null; }
    }
}
