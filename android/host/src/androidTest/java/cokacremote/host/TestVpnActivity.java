package cokacremote.host;

import android.app.Activity;
import android.content.Intent;
import android.net.VpnService;
import android.os.Bundle;

/** Turns {@link TestVpn} on, or off with the extra "off". */
public class TestVpnActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        // Also needed when the tests have allowed it: this makes the app the one whose VPN it is.
        if (VpnService.prepare(this) != null) throw new IllegalStateException("The tests may not make a VPN");
        startService(new Intent(this, TestVpn.class).putExtras(getIntent()));
        finish();
    }
}
