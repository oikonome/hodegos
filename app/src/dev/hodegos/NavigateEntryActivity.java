package dev.hodegos;

import android.app.Activity;
import android.content.Intent;
import android.location.Geocoder;
import android.os.Bundle;
import android.util.Log;
import dev.hodegos.route.GeoUri;

/**
 * The door for destinations from other apps: a "geo:" link (VIEW) or shared text (SEND). It shows nothing. It
 * reads two numbers and a label, or words for the search box, out of what arrived (GeoUri.handover, self-tested)
 * and passes only those on to {@link NavigateActivity}, marked as coming from outside; then it is gone.
 * NavigateActivity itself is not exported, so no other app can set its extras (a label such as "Home" over
 * someone else's coordinates). Nothing starts until the user taps Start there.
 *
 * Privacy: what arrives is never logged.
 */
public class NavigateEntryActivity extends Activity {
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        try {
            forward(getIntent());
        } catch (RuntimeException e) {          // an intent built to break its reader
            Log.w(DashService.TAG, "shared place: " + e.getClass().getSimpleName());
        }
        finish();
    }

    private void forward(Intent i) {
        Intent out = new Intent(this, NavigateActivity.class);
        // replayed from the Recents list: the old destination is not planned again, the screen just opens
        boolean replay = i == null || (i.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0;
        if (!replay) {
            GeoUri.Handover h = null;
            try {
                String action = i.getAction();
                if (Intent.ACTION_VIEW.equals(action)) h = GeoUri.handover(true, i.getDataString());
                else if (Intent.ACTION_SEND.equals(action)) {
                    CharSequence text = i.getCharSequenceExtra(Intent.EXTRA_TEXT);
                    h = GeoUri.handover(false, text == null ? null : text.toString(), Geocoder.isPresent());
                }
            } catch (RuntimeException e) {
                h = null;
            }
            out.putExtra(NavigateActivity.EXTRA_EXTERNAL, true);
            if (h == null || h.empty()) out.putExtra(NavigateActivity.EXTRA_EMPTY, true);
            else if (h.place != null) out.putExtra(NavigateActivity.EXTRA_LAT, h.place.lat).putExtra(NavigateActivity.EXTRA_LON, h.place.lon)
                    .putExtra(NavigateActivity.EXTRA_NAME, h.label);
            else out.putExtra(NavigateActivity.EXTRA_QUERY, h.query);
        }
        startActivity(out);
    }
}
