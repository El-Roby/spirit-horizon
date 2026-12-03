package fr.spirit.horizon.live;

import net.prototux.aare.R;

import androidx.car.app.CarContext;
import androidx.car.app.model.CarIcon;
import androidx.car.app.model.DateTimeWithZone;
import androidx.car.app.model.Distance;
import androidx.car.app.navigation.model.Destination;
import androidx.car.app.navigation.model.Maneuver;
import androidx.car.app.navigation.model.Step;
import androidx.car.app.navigation.model.TravelEstimate;
import androidx.car.app.navigation.model.Trip;
import androidx.core.graphics.drawable.IconCompat;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * V0.54 : trajet au format de la Car App Library. AARE le transmet à la voiture
 * (combiné de la Mach-E, tableau de bord AARE) par son pont d'état de navigation.
 */
final class SpiritTrip {
    private static final Pattern EXIT = Pattern.compile("sortie (\\d+)");

    private SpiritTrip() { }

    /** Trajet en cours de calcul (aucune étape) : la voiture garde le guidage actif. */
    static Trip loading() {
        return new Trip.Builder().setLoading(true).build();
    }

    static Trip build(CarContext context, GuidanceRoute.Turn turn, double untilMeters,
            double remainingMeters, double remainingSeconds, String destination) {
        long now = System.currentTimeMillis();
        double share = remainingMeters > 0 ? Math.min(1, Math.max(0, untilMeters) / remainingMeters) : 0;
        TravelEstimate stepEstimate = estimate(untilMeters, remainingSeconds * share, now);
        TravelEstimate tripEstimate = estimate(remainingMeters, remainingSeconds, now);
        Step.Builder step = new Step.Builder(turn.text())
            .setManeuver(maneuver(context, turn));
        String road = roadOf(turn);
        if (!road.isEmpty()) step.setRoad(road);
        return new Trip.Builder()
            .addStep(step.build(), stepEstimate)
            .addDestination(new Destination.Builder().setName(destination).build(), tripEstimate)
            .setLoading(false)
            .build();
    }

    private static TravelEstimate estimate(double meters, double seconds, long now) {
        long secs = Math.max(0, Math.round(seconds));
        return new TravelEstimate.Builder(distance(meters),
                DateTimeWithZone.create(now + secs * 1000, TimeZone.getDefault()))
            .setRemainingTimeSeconds(secs).build();
    }

    /** 850 m · 1,2 km · 24 km, comme sur la carte de virage. */
    static Distance distance(double meters) {
        double m = Math.max(0, meters);
        if (m < 1000) return Distance.create(m < 100 ? Math.round(m / 10) * 10 : Math.round(m / 50) * 50,
            Distance.UNIT_METERS);
        if (m < 10000) return Distance.create(Math.round(m / 100) / 10.0, Distance.UNIT_KILOMETERS_P1);
        return Distance.create(Math.round(m / 1000), Distance.UNIT_KILOMETERS);
    }

    /** « Tournez à droite vers Rue de Genève » → « Rue de Genève ». */
    private static String roadOf(GuidanceRoute.Turn turn) {
        String text = turn.text();
        int at = text.indexOf(" vers ");
        if (at >= 0) return text.substring(at + 6).trim();
        return turn.ref() == null ? "" : turn.ref().trim();
    }

    static Maneuver maneuver(CarContext context, GuidanceRoute.Turn turn) {
        int type = typeOf(turn);
        Maneuver.Builder builder = new Maneuver.Builder(type)
            .setIcon(new CarIcon.Builder(IconCompat.createWithResource(context, R.drawable.ic_maneuver)).build());
        if (type == Maneuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CCW) builder.setRoundaboutExitNumber(exitOf(turn));
        return builder.build();
    }

    private static int exitOf(GuidanceRoute.Turn turn) {
        Matcher m = EXIT.matcher(turn.text());
        return m.find() ? Math.max(1, Integer.parseInt(m.group(1))) : 1;
    }

    /** Types OSRM (type + modifier) → types de manœuvre de la Car App Library (circulation à droite). */
    static int typeOf(GuidanceRoute.Turn turn) {
        String type = turn.type() == null ? "" : turn.type();
        String mod = turn.modifier() == null ? "" : turn.modifier();
        boolean left = mod.contains("left");
        boolean right = mod.contains("right");
        switch (type) {
            case "depart": return Maneuver.TYPE_DEPART;
            case "arrive":
                return left ? Maneuver.TYPE_DESTINATION_LEFT : right ? Maneuver.TYPE_DESTINATION_RIGHT
                    : Maneuver.TYPE_DESTINATION;
            case "roundabout": case "rotary": case "roundabout turn":
                return EXIT.matcher(turn.text()).find() ? Maneuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CCW
                    : Maneuver.TYPE_ROUNDABOUT_ENTER_CCW;
            case "exit roundabout": case "exit rotary": return Maneuver.TYPE_ROUNDABOUT_EXIT_CCW;
            case "merge":
                return left ? Maneuver.TYPE_MERGE_LEFT : right ? Maneuver.TYPE_MERGE_RIGHT
                    : Maneuver.TYPE_MERGE_SIDE_UNSPECIFIED;
            case "on ramp":
                if (mod.startsWith("slight")) return left ? Maneuver.TYPE_ON_RAMP_SLIGHT_LEFT : Maneuver.TYPE_ON_RAMP_SLIGHT_RIGHT;
                if (mod.startsWith("sharp")) return left ? Maneuver.TYPE_ON_RAMP_SHARP_LEFT : Maneuver.TYPE_ON_RAMP_SHARP_RIGHT;
                return left ? Maneuver.TYPE_ON_RAMP_NORMAL_LEFT : Maneuver.TYPE_ON_RAMP_NORMAL_RIGHT;
            case "off ramp":
                if (mod.startsWith("slight") || mod.isEmpty() || "straight".equals(mod))
                    return left ? Maneuver.TYPE_OFF_RAMP_SLIGHT_LEFT : Maneuver.TYPE_OFF_RAMP_SLIGHT_RIGHT;
                return left ? Maneuver.TYPE_OFF_RAMP_NORMAL_LEFT : Maneuver.TYPE_OFF_RAMP_NORMAL_RIGHT;
            case "fork": case "keep":
                return left ? Maneuver.TYPE_FORK_LEFT : right ? Maneuver.TYPE_FORK_RIGHT : Maneuver.TYPE_STRAIGHT;
            default:
                return turnOf(mod);
        }
    }

    private static int turnOf(String mod) {
        switch (mod) {
            case "uturn": return Maneuver.TYPE_U_TURN_LEFT;
            case "sharp left": return Maneuver.TYPE_TURN_SHARP_LEFT;
            case "sharp right": return Maneuver.TYPE_TURN_SHARP_RIGHT;
            case "slight left": return Maneuver.TYPE_TURN_SLIGHT_LEFT;
            case "slight right": return Maneuver.TYPE_TURN_SLIGHT_RIGHT;
            case "left": return Maneuver.TYPE_TURN_NORMAL_LEFT;
            case "right": return Maneuver.TYPE_TURN_NORMAL_RIGHT;
            default: return Maneuver.TYPE_STRAIGHT;
        }
    }
}
