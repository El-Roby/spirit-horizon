package fr.spirit.horizon.live;

import android.content.Intent;
import android.net.Uri;

final class MapsNavigation {
    private MapsNavigation() {}

    static Intent directions(double latitude, double longitude) {
        Uri target = Uri.parse("google.navigation:q=" + latitude + "," + longitude + "&mode=d");
        return new Intent(Intent.ACTION_VIEW, target).setPackage("com.google.android.apps.maps");
    }
}
