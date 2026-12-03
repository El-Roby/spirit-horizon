package fr.spirit.horizon.live;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.SystemClock;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import java.io.IOException;
import android.webkit.WebChromeClient;
import org.json.JSONObject;
import org.json.JSONException;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.text.NumberFormat;
import java.util.LinkedHashMap;
import java.util.Locale;

public final class MainActivity extends Activity {
    private record Adapter(BluetoothDevice device, String name, boolean ble) {}
    private final Handler main = new Handler(Looper.getMainLooper());
    private final LinkedHashMap<String, Adapter> discovered = new LinkedHashMap<>();
    private BluetoothAdapter bluetooth;
    private BluetoothLeScanner scanner;
    private ScanCallback scanCallback;
    private Runnable scanEnd;
    private AlertDialog choices;
    private TextView battery;
    private TextView status;
    private Button connect;
    private Button disconnect;
    private Elm.Link session;
    private Thread reader;
    private final Runnable refreshCarStation = new Runnable() {
        @Override public void run() {
            if (web == null || telemetryPaused) return;
            sendTelemetry();
            main.postDelayed(this, 2000);
        }
    };
    private int carJob;
    private volatile boolean telemetryPaused;
    private LinearLayout home;
    private Button openLive;
    private WebView web;
    private static final Uri PREVIEW = Uri.parse("https://appassets.androidplatform.net/");
    private boolean pageReady;
    private Location position;
    private LocationManager gps;
    private double batteryValue;
    private long batteryAt;
    private long batteryElapsed;
    private final LocationListener gpsListener = fix -> {
        position = fix;
        sendTelemetry();
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        BluetoothManager manager = getSystemService(BluetoothManager.class);
        bluetooth = manager == null ? null : manager.getAdapter();
        int padding = Math.round(24 * getResources().getDisplayMetrics().density);
        LinearLayout layout = home = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        layout.setPadding(padding, padding, padding, padding);
        layout.setBackgroundColor(Color.rgb(14, 26, 44));
        layout.addView(label("SPIRIT HORIZON LIVE", 18, 0xff8ceeff));
        layout.addView(label("Batterie haute tension · Lecture seule", 17, 0xffb7cadf));
        battery = label("— %", 68, 0xffe8fbff);
        layout.addView(battery);
        status = label("À l’arrêt, mets Spirit en mode READY puis cherche ton Vgate.", 16, 0xffb7cadf);
        status.setAccessibilityLiveRegion(TextView.ACCESSIBILITY_LIVE_REGION_POLITE);
        layout.addView(status);
        connect = new Button(this);
        connect.setText("Rechercher le Vgate");
        connect.setOnClickListener(view -> requestScan());
        layout.addView(connect);
        disconnect = new Button(this);
        disconnect.setText("Déconnecter");
        disconnect.setEnabled(false);
        disconnect.setOnClickListener(view -> stop("Vgate déconnecté."));
        layout.addView(disconnect);
        openLive = new Button(this);
        openLive.setText("Ouvrir le suivi en direct");
        openLive.setEnabled(true);
        openLive.setOnClickListener(view -> openDashboard());
        layout.addView(openLive);
        Button maps = new Button(this);
        maps.setText("Guider vers l’arrêt choisi sur le SYNC");
        maps.setOnClickListener(view -> openSelectedStop());
        layout.addView(maps);
        gps = getSystemService(LocationManager.class);
        setContentView(layout);
    }

    private void openSelectedStop() {
        CarStation station = CarStation.current();
        if (station == null || !station.reachable()) {
            status.setText("Choisis d’abord un trajet ou une borne sur le SYNC.");
            return;
        }
        try {
            startActivity(MapsNavigation.directions(station.latitude(), station.longitude()));
        } catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
            status.setText("Google Maps est indisponible sur le téléphone.");
        }
    }

    private void openDashboard() {
        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.VERTICAL);
        Button back = new Button(this);
        back.setText("Retour au lecteur Vgate");
        back.setOnClickListener(view -> {
            CarStation.clear();
            closeDashboard();
        });
        shell.addView(back);
        WebView current = web = new WebView(this);
        SpiritCarService.command = this::runCarCommand;
        current.getSettings().setJavaScriptEnabled(true);
        current.getSettings().setDomStorageEnabled(true);
        current.getSettings().setAllowFileAccess(false);
        current.getSettings().setAllowContentAccess(false);
        current.setWebChromeClient(new WebChromeClient());
        current.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri target = request.getUrl();
                if (request.isForMainFrame() && request.hasGesture() &&
                        localOrigin(target) && "/navigate".equals(target.getPath())) {
                    navigateTo(target);
                    return true;
                }
                return !samePage(target);
            }
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (!localOrigin(uri)) return null;
                String path = uri.getPath();
                if (path == null || !path.matches("/[a-zA-Z0-9_./-]*") || path.contains("..")) {
                    return new WebResourceResponse("text/plain", "UTF-8", null);
                }
                String file = path.length() == 1 ? "index.html" : path.substring(1);
                String type = file.endsWith(".html") ? "text/html" :
                    file.endsWith(".css") ? "text/css" :
                    file.endsWith(".mjs") || file.endsWith(".js") ? "text/javascript" :
                    file.endsWith(".json") ? "application/json" :
                    file.endsWith(".png") ? "image/png" : "text/plain";
                try {
                    return new WebResourceResponse(type, type.startsWith("image/") ? null : "UTF-8",
                        getAssets().open(file));
                } catch (IOException missing) {
                    return new WebResourceResponse("text/plain", "UTF-8", null);
                }
            }
            @Override public void onPageFinished(WebView view, String url) {
                if (web == view && samePage(Uri.parse(url))) {
                    pageReady = true;
                    main.removeCallbacks(refreshCarStation);
                    main.post(refreshCarStation);
                }
            }
        });
        shell.addView(current, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(shell);
        Uri uri = PREVIEW;
        if (batteryAt != 0 && SystemClock.elapsedRealtime() - batteryElapsed <= 12000) {
            uri = PREVIEW.buildUpon().encodedFragment("spirit=vgate&soc=" + batteryValue + "&at=" + batteryAt).build();
        }
        current.loadUrl(uri.toString());
        startGps();
    }

    private void navigateTo(Uri target) {
        try {
            double latitude = Double.parseDouble(target.getQueryParameter("lat"));
            double longitude = Double.parseDouble(target.getQueryParameter("lng"));
            if (!Double.isFinite(latitude) || !Double.isFinite(longitude) ||
                    Math.abs(latitude) > 90 || Math.abs(longitude) > 180) return;
            startActivity(MapsNavigation.directions(latitude, longitude));
        } catch (ActivityNotFoundException missing) {
            Toast.makeText(this, "Google Maps n’est pas installé.", Toast.LENGTH_LONG).show();
        } catch (IllegalArgumentException | NullPointerException invalid) {
            Toast.makeText(this, "Destination indisponible.", Toast.LENGTH_SHORT).show();
        }
    }

    private boolean localOrigin(Uri url) {
        return PREVIEW.getScheme().equals(url.getScheme()) &&
            PREVIEW.getHost().equals(url.getHost()) && url.getPort() == -1;
    }

    private boolean samePage(Uri url) {
        return localOrigin(url) && "/".equals(url.getPath());
    }

    private void startGps() {
        if (web == null || gps == null) return;
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION}, 2);
            return;
        }
        watchGps();
    }

    private void watchGps() {
        if (gps == null || web == null ||
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return;
        try {
            gps.requestLocationUpdates(LocationManager.GPS_PROVIDER, 2500, 0, gpsListener, Looper.getMainLooper());
        } catch (RuntimeException ignored) { }
    }

    private void sendTelemetry() {
        if (web == null || !pageReady || web.getUrl() == null || !samePage(Uri.parse(web.getUrl()))) return;
        String payload = "null";
        CarStation.VehicleBattery vehicle = CarStation.recentVehicleBattery();
        if (vehicle != null || (position != null && position.hasAccuracy())) {
            try {
                JSONObject reading = new JSONObject();
                if (vehicle != null) {
                    reading.put("battery", vehicle.percent());
                    reading.put("batteryAt", vehicle.measuredAt());
                    reading.put("batterySource", "sync");
                } else if (batteryAt != 0 && SystemClock.elapsedRealtime() - batteryElapsed <= 18000) {
                    reading.put("battery", batteryValue);
                    reading.put("batteryAt", batteryAt);
                }
                if (position != null && position.hasAccuracy()) {
                    reading.put("latitude", position.getLatitude());
                    reading.put("longitude", position.getLongitude());
                    reading.put("accuracy", position.getAccuracy());
                    reading.put("positionAt", position.getTime());
                }
                payload = reading.toString();
            } catch (JSONException ignored) { }
        }
        WebView source = web;
        source.evaluateJavascript("window.spiritReceiveLive?.(" + payload + ")", result -> {
            if (web == source) CarStation.update(result);
        });
    }

    private void runCarCommand(int index, java.util.function.Consumer<JSONObject> complete) {
        WebView source = web;
        if (source == null || !pageReady || telemetryPaused) {
            complete.accept(null);
            return;
        }
        int job = ++carJob;
        source.evaluateJavascript("window.spiritCarCommand?.(" + job + "," + index + ")", ignored ->
            pollCarCommand(source, job, SystemClock.elapsedRealtime() + 120_000, complete));
    }

    private void pollCarCommand(WebView source, int job, long deadline,
                                java.util.function.Consumer<JSONObject> complete) {
        if (web != source || job != carJob || SystemClock.elapsedRealtime() > deadline) {
            complete.accept(null);
            return;
        }
        source.evaluateJavascript("window.spiritCarJob", result -> {
            try {
                JSONObject value = new JSONObject(result);
                if (value.optInt("job") == job) {
                    JSONObject station = value.optJSONObject("station");
                    if (station != null) CarStation.update(station.toString());
                    complete.accept(value);
                    return;
                }
            } catch (JSONException ignored) { }
            main.postDelayed(() -> pollCarCommand(source, job, deadline, complete), 800);
        });
    }

    private void closeDashboard() {
        SpiritCarService.command = null;
        main.removeCallbacks(refreshCarStation);
        if (web == null) return;
        if (gps != null) gps.removeUpdates(gpsListener);
        position = null;
        pageReady = false;
        WebView old = web;
        web = null;
        setContentView(home);
        ((android.view.ViewGroup) old.getParent()).removeView(old);
        old.destroy();
    }

    private TextView label(String text, int size, int color) {
        TextView label = new TextView(this);
        label.setText(text);
        label.setTextSize(size);
        label.setTextColor(color);
        label.setPadding(0, 0, 0, Math.round(10 * getResources().getDisplayMetrics().density));
        return label;
    }

    private void requestScan() {
        if (bluetooth == null) {
            status.setText("Bluetooth indisponible sur ce téléphone.");
            return;
        }
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT}, 1);
            return;
        }
        if (!bluetooth.isEnabled()) {
            status.setText("Active le Bluetooth, puis relance la recherche.");
            return;
        }
        discover();
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(request, permissions, grants);
        if (request == 2) { watchGps(); return; }
        if (request != 1) return;
        if (grants.length == 2 && grants[0] == PackageManager.PERMISSION_GRANTED &&
            grants[1] == PackageManager.PERMISSION_GRANTED) requestScan();
        else status.setText("Autorise les appareils à proximité pour trouver le Vgate.");
    }

    private static boolean isAdapter(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.contains("vgate") || lower.contains("vlinker") || lower.contains("obd") ||
            lower.contains("icar") || lower.contains("elm327");
    }

    private void discover() {
        discovered.clear();
        battery.setText("— %");
        status.setText("Recherche Bluetooth…");
        connect.setEnabled(false);
        for (BluetoothDevice device : bluetooth.getBondedDevices()) {
            String name = device.getName();
            if (isAdapter(name) && device.getType() != BluetoothDevice.DEVICE_TYPE_LE) {
                discovered.put(device.getAddress() + " classic", new Adapter(device, name, false));
            }
        }
        scanner = bluetooth.getBluetoothLeScanner();
        if (scanner == null) { choose(); return; }
        scanCallback = new ScanCallback() {
            @Override public void onScanResult(int type, ScanResult result) {
                BluetoothDevice device = result.getDevice();
                var record = result.getScanRecord();
                String label = record != null && record.getDeviceName() != null ?
                    record.getDeviceName() : device.getName();
                boolean knownService = record != null && record.getServiceUuids() != null &&
                    record.getServiceUuids().stream().anyMatch(id -> BluetoothLinks.Ble.SERVICES.contains(id.getUuid()));
                main.post(() -> {
                    if (scanCallback == this && (isAdapter(label) || knownService)) {
                        discovered.put(device.getAddress() + " ble",
                            new Adapter(device, label == null ? "Adaptateur BLE" : label, true));
                    }
                });
            }
            @Override public void onScanFailed(int error) {
                main.post(() -> { if (scanCallback == this) choose(); });
            }
        };
        try {
            scanner.startScan(scanCallback);
            scanEnd = this::choose;
            main.postDelayed(scanEnd, 5500);
        } catch (RuntimeException failure) {
            choose();
        }
    }

    private void endScan() {
        if (scanEnd != null) main.removeCallbacks(scanEnd);
        scanEnd = null;
        if (scanCallback != null && scanner != null) {
            try { scanner.stopScan(scanCallback); } catch (RuntimeException ignored) { }
        }
        scanCallback = null;
    }

    private void choose() {
        endScan();
        connect.setEnabled(true);
        if (discovered.isEmpty()) {
            status.setText("Vgate introuvable. Vérifie son branchement. Si c’est un modèle Bluetooth classique, associe-le dans les réglages Android.");
            return;
        }
        Adapter[] adapters = discovered.values().toArray(new Adapter[0]);
        CharSequence[] names = new CharSequence[adapters.length];
        for (int i = 0; i < adapters.length; i++) {
            Adapter adapter = adapters[i];
            names[i] = adapter.name() + (adapter.ble() ? " · BLE" : " · Bluetooth classique");
        }
        status.setText("Choisis ton adaptateur.");
        choices = new AlertDialog.Builder(this).setTitle("Choisir le Vgate")
            .setItems(names, (dialog, position) -> start(adapters[position]))
            .setNegativeButton("Annuler", null).show();
    }

    private void start(Adapter adapter) {
        Elm.Link link = adapter.ble() ? new BluetoothLinks.Ble(this, adapter.device()) :
            new BluetoothLinks.Classic(adapter.device());
        session = link;
        connect.setEnabled(false);
        disconnect.setEnabled(true);
        status.setText("Connexion à " + adapter.name() + "…");
        main.postDelayed(() -> {
            if (session == link && battery.getText().toString().equals("— %")) {
                stop("Pas de lecture. Vérifie que Spirit est en mode READY et que le Vgate est libre.");
            }
        }, 20000);
        reader = new Thread(() -> read(link, adapter.name()), "spirit-obd");
        reader.start();
    }

    private void read(Elm.Link link, String name) {
        NumberFormat number = NumberFormat.getNumberInstance(Locale.FRANCE);
        number.setMaximumFractionDigits(1);
        try {
            link.open();
            Elm.initialize(link);
            while (!Thread.currentThread().isInterrupted()) {
                if (telemetryPaused) {
                    Thread.sleep(1000);
                    continue;
                }
                double value = Elm.battery(link);
                long at = System.currentTimeMillis();
                long elapsed = SystemClock.elapsedRealtime();
                main.post(() -> {
                    if (session == link) {
                        batteryValue = value;
                        batteryAt = at;
                        batteryElapsed = elapsed;
                        CarStation.updateBattery(value, elapsed);
                        openLive.setEnabled(true);
                        battery.setText(number.format(value) + " %");
                        status.setText("Lu via " + name + " · actualisé toutes les 5 s");
                        sendTelemetry();
                    }
                });
                Thread.sleep(5000);
            }
        } catch (Exception failure) {
            if (!Thread.currentThread().isInterrupted()) {
                String message = failure.getMessage();
                main.post(() -> {
                    if (session == link) stop(message == null ? "Lecture interrompue." : message);
                });
            }
        } finally {
            link.close();
        }
    }

    private void stop(String message) {
        Elm.Link link = session;
        session = null;
        batteryAt = 0;
        CarStation.clearBattery();
        openLive.setEnabled(true);
        sendTelemetry();
        if (reader != null) reader.interrupt();
        reader = null;
        if (link != null) link.close();
        battery.setText("— %");
        status.setText(message);
        connect.setEnabled(true);
        disconnect.setEnabled(false);
    }

    @Override protected void onStart() {
        super.onStart();
        if (telemetryPaused) {
            telemetryPaused = false;
            watchGps();
            main.removeCallbacks(refreshCarStation);
            main.post(refreshCarStation);
        }
    }

    @Override protected void onStop() {
        main.removeCallbacks(refreshCarStation);
        if (web != null && !isFinishing()) {
            telemetryPaused = true;
            position = null;
            if (gps != null) gps.removeUpdates(gpsListener);
            sendTelemetry();
            super.onStop();
            return;
        }
        closeDashboard();
        endScan();
        if (choices != null) choices.dismiss();
        stop("Session arrêtée. Relance la recherche pour lire la batterie.");
        super.onStop();
    }

    @Override protected void onDestroy() {
        if (web != null) closeDashboard();
        if (session != null) stop("Session arrêtée.");
        super.onDestroy();
    }
}
