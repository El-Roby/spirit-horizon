package fr.spirit.horizon.live;

import java.io.IOException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class Elm {
    interface Link extends AutoCloseable {
        void open() throws Exception;
        String exchange(String command) throws Exception;
        void close();
    }

    private static final String[] SETUP = {
        "ATE0", "ATL0", "ATS0", "ATH0", "ATSP6", "ATSH7E4", "ATCRA7EC"
    };
    private static final Pattern BATTERY = Pattern.compile("^624845([0-9A-F]{2})(?:[0-9A-F]{2})*$");

    static void initialize(Link link) throws Exception {
        for (String command : SETUP) {
            if (!link.exchange(command).contains("OK")) {
                throw new IOException("Initialisation Vgate refusée (" + command + ").");
            }
        }
    }

    static double battery(Link link) throws Exception {
        return parseBattery(link.exchange("224845"));
    }

    static double parseBattery(String response) throws IOException {
        for (String line : response.toUpperCase(java.util.Locale.ROOT).split("[\r\n]+")) {
            Matcher match = BATTERY.matcher(line.replaceAll("[\\s>]", ""));
            if (match.matches()) {
                int raw = Integer.parseInt(match.group(1), 16);
                if (raw <= 200) return raw / 2.0;
            }
        }
        throw new IOException("Aucune valeur batterie exploitable. Vérifie que Spirit est en mode READY.");
    }
}
