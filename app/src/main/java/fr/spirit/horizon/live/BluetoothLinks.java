package fr.spirit.horizon.live;

import android.bluetooth.*;
import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

final class BluetoothLinks {
    private static final int LIMIT = 4096;
    private static final long TIMEOUT = 5000;

    static final class Classic implements Elm.Link {
        private final BluetoothDevice device;
        private volatile BluetoothSocket socket;
        private volatile boolean closed;

        Classic(BluetoothDevice device) { this.device = device; }

        public void open() throws Exception {
            BluetoothSocket candidate = device.createRfcommSocketToServiceRecord(
                UUID.fromString("00001101-0000-1000-8000-00805f9b34fb"));
            socket = candidate;
            if (closed) {
                candidate.close();
                throw new IOException("Session arrêtée.");
            }
            candidate.connect();
        }

        public String exchange(String command) throws Exception {
            BluetoothSocket current = socket;
            current.getOutputStream().write((command + "\r").getBytes(StandardCharsets.US_ASCII));
            current.getOutputStream().flush();
            InputStream input = current.getInputStream();
            ByteArrayOutputStream response = new ByteArrayOutputStream();
            long deadline = android.os.SystemClock.elapsedRealtime() + TIMEOUT;
            while (android.os.SystemClock.elapsedRealtime() < deadline && response.size() < LIMIT) {
                if (closed) throw new IOException("Session arrêtée.");
                if (input.available() == 0) {
                    Thread.sleep(20);
                    continue;
                }
                int value = input.read();
                if (value == '>') return response.toString(StandardCharsets.US_ASCII.name());
                if (value < 0) break;
                response.write(value);
            }
            throw new IOException("Le Vgate n’a pas répondu. Vérifie sa connexion.");
        }

        public void close() {
            closed = true;
            BluetoothSocket current = socket;
            if (current != null) try { current.close(); } catch (IOException ignored) { }
        }
    }

    static final class Ble extends BluetoothGattCallback implements Elm.Link {
        private static final UUID CCC = shortId("2902");
        static final List<UUID> SERVICES = List.of(
            shortId("fff0"), shortId("ffe0"), shortId("18f0"),
            UUID.fromString("e7810a71-73ae-499d-8c15-faa9aef0c3f2"),
            UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        );

        private final Context context;
        private final BluetoothDevice device;
        private final LinkedBlockingQueue<Boolean> ready = new LinkedBlockingQueue<>(1);
        private final LinkedBlockingQueue<byte[]> data = new LinkedBlockingQueue<>(64);
        private final LinkedBlockingQueue<Boolean> writes = new LinkedBlockingQueue<>(1);
        private volatile BluetoothGatt gatt;
        private volatile boolean closed;
        private BluetoothGattCharacteristic tx;
        private int writeMode;

        Ble(Context context, BluetoothDevice device) {
            this.context = context;
            this.device = device;
        }

        public void open() throws Exception {
            BluetoothGatt connection = device.connectGatt(context, false, this, BluetoothDevice.TRANSPORT_LE);
            gatt = connection;
            if (closed && connection != null) connection.close();
            if (connection == null || !Boolean.TRUE.equals(ready.poll(10, TimeUnit.SECONDS))) {
                throw new IOException("Profil Bluetooth du Vgate indisponible ou connexion occupée.");
            }
        }

        @Override public void onConnectionStateChange(BluetoothGatt link, int status, int state) {
            if (closed) return;
            if (status == BluetoothGatt.GATT_SUCCESS && state == BluetoothProfile.STATE_CONNECTED &&
                link.discoverServices()) return;
            ready.offer(false);
            writes.offer(false);
            data.offer(new byte[0]);
        }

        @Override public void onServicesDiscovered(BluetoothGatt link, int status) {
            if (closed || status != BluetoothGatt.GATT_SUCCESS) { ready.offer(false); return; }
            for (UUID id : SERVICES) {
                BluetoothGattService service = link.getService(id);
                if (service == null) continue;
                BluetoothGattCharacteristic notify = null;
                BluetoothGattCharacteristic write = null;
                for (BluetoothGattCharacteristic characteristic : service.getCharacteristics()) {
                    int props = characteristic.getProperties();
                    if ((props & (BluetoothGattCharacteristic.PROPERTY_NOTIFY |
                        BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0 &&
                        characteristic.getDescriptor(CCC) != null && notify == null) notify = characteristic;
                    if ((props & (BluetoothGattCharacteristic.PROPERTY_WRITE |
                        BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0 &&
                        (write == null || write == notify)) write = characteristic;
                }
                if (notify == null || write == null) continue;
                tx = write;
                writeMode = (write.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0 ?
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT : BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
                byte[] enable = (notify.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0 ?
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE : BluetoothGattDescriptor.ENABLE_INDICATION_VALUE;
                if (link.setCharacteristicNotification(notify, true) &&
                    link.writeDescriptor(notify.getDescriptor(CCC), enable) == BluetoothStatusCodes.SUCCESS) return;
            }
            ready.offer(false);
        }

        @Override public void onDescriptorWrite(BluetoothGatt link, BluetoothGattDescriptor descriptor, int status) {
            ready.offer(status == BluetoothGatt.GATT_SUCCESS);
        }

        @Override public void onCharacteristicWrite(BluetoothGatt link, BluetoothGattCharacteristic characteristic,
                                                       int status) {
            writes.offer(status == BluetoothGatt.GATT_SUCCESS);
        }

        @Override public void onCharacteristicChanged(BluetoothGatt link, BluetoothGattCharacteristic characteristic,
                                                         byte[] value) {
            if (!closed) data.offer(value.clone());
        }

        public String exchange(String command) throws Exception {
            if (closed) throw new IOException("Session arrêtée.");
            data.clear();
            writes.clear();
            byte[] bytes = (command + "\r").getBytes(StandardCharsets.US_ASCII);
            if (gatt.writeCharacteristic(tx, bytes, writeMode) != BluetoothStatusCodes.SUCCESS ||
                !Boolean.TRUE.equals(writes.poll(TIMEOUT, TimeUnit.MILLISECONDS))) {
                throw new IOException("Transmission Bluetooth interrompue.");
            }
            ByteArrayOutputStream response = new ByteArrayOutputStream();
            long deadline = android.os.SystemClock.elapsedRealtime() + TIMEOUT;
            while (response.size() < LIMIT) {
                long remaining = deadline - android.os.SystemClock.elapsedRealtime();
                if (remaining <= 0) break;
                byte[] packet = data.poll(remaining, TimeUnit.MILLISECONDS);
                if (packet == null || packet.length == 0) break;
                for (byte value : packet) {
                    if (value == '>') return response.toString(StandardCharsets.US_ASCII.name());
                    response.write(value);
                }
            }
            throw new IOException("Le Vgate n’a pas répondu. Vérifie sa connexion.");
        }

        public void close() {
            closed = true;
            ready.offer(false);
            writes.offer(false);
            data.offer(new byte[0]);
            BluetoothGatt current = gatt;
            if (current != null) current.close();
        }

        private static UUID shortId(String id) {
            return UUID.fromString("0000" + id + "-0000-1000-8000-00805f9b34fb");
        }
    }
}
