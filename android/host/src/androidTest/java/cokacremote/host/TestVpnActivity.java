package cokacremote.host;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/** Turns {@link TestVpn} on, or off with the extra "off". */
public class TestVpnActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        startService(new Intent(this, TestVpn.class).putExtras(getIntent()));
        finish();
    }
}
