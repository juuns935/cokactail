package cokacremote.host;

import android.content.Intent;
import android.net.VpnService;
import android.os.ParcelFileDescriptor;
import java.io.IOException;

/**
 * Stands in for Tailscale on an emulator: a real VPN interface with addresses of Tailscale, behind
 * which there is nobody. So the app finds, checks and uses it as it does on a tablet. Java, because
 * the test APK has no Kotlin library of its own and this runs in its own process.
 */
public class TestVpn extends VpnService {
    static final String V4 = "100.101.102.103";
    static final String V6 = "fd7a:115c:a1e0::6766";

    private ParcelFileDescriptor network;

    @Override
    public int onStartCommand(Intent intent, int flags, int id) {
        end();
        if (intent.hasExtra("off")) {
            stopSelf();
        } else {
            Builder builder = new Builder().setSession("test").addAddress(V4, 32).addRoute("100.64.0.0", 10);
            // Without it the addresses are such as a phone company gives out.
            if (!intent.hasExtra("carrier")) builder.addAddress(V6, 128).addRoute("fd7a:115c:a1e0::", 48);
            network = builder.establish();
            if (network == null) throw new IllegalStateException("Android does not let the tests make a VPN");
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        end();
        super.onDestroy();
    }

    private void end() {
        try {
            if (network != null) network.close();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        network = null;
    }
}
