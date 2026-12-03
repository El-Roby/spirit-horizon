package fr.spirit.horizon.live;

import net.prototux.aare.R;

import android.content.Context;
import androidx.car.app.model.CarIcon;
import androidx.core.graphics.drawable.IconCompat;
import java.util.regex.Pattern;

/** Small operator badges for the charging list and the dashboard. */
public enum RechargeNetwork {
    IONITY("IONITY", 0xFF6542B7, "ionity"),
    TESLA("TESLA", 0xFFB62338, "tesla|supercharger"),
    FASTNED("FASTNED", 0xFFFFD444, "fastned"),
    ALLEGO("ALLEGO", 0xFF146861, "allego"),
    ELECTRA("ELECTRA", 0xFF236138, "electra"),
    SIG("SIG", 0xFF534B38, "sig"),
    SHELL("SHELL", 0xFFFFCB27, "shell(?: recharge)?");

    public final String label;
    public final int color;
    private final Pattern names;

    RechargeNetwork(String label, int color, String names) {
        this.label = label;
        this.color = color;
        this.names = Pattern.compile("\\b(?:" + names + ")\\b", Pattern.CASE_INSENSITIVE);
    }

    public static RechargeNetwork identify(String description) {
        for (RechargeNetwork network : values()) {
            if (network.names.matcher(description).find()) return network;
        }
        return null;
    }

    CarIcon rowIcon(Context context) {
        int image = switch (this) {
            case ALLEGO -> R.drawable.logo_allego;
            case ELECTRA -> R.drawable.logo_electra;
            case FASTNED -> R.drawable.logo_fastned;
            case IONITY -> R.drawable.logo_ionity;
            case SHELL -> R.drawable.logo_shell;
            case SIG -> R.drawable.logo_sig;
            case TESLA -> R.drawable.logo_tesla;
        };
        return new CarIcon.Builder(IconCompat.createWithResource(context, image)).build();
    }
}
