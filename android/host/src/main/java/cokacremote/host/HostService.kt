package cokacremote.host

import android.app.Activity
import android.app.ActivityManager
import android.app.ActivityManager.RunningAppProcessInfo
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.system.Os
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import javax.net.ssl.SSLContext

private const val CHANNEL = "sharing"
private const val NOTE = 1

/**
 * The host, from the moment the user shares the screen until they stop it. It is a foreground
 * service because Android 17 cuts an app off the network that has none and is not in front.
 */
class HostService : Service() {
    private val thread = HandlerThread("host").apply { start() }
    private val handler = Handler(thread.looper)
    private lateinit var settings: HostSettings
    private lateinit var log: AccessLog
    private lateinit var identity: Identity
    private lateinit var viewing: Viewing
    private lateinit var routes: HostRoutes

    // Written on the thread above, read on those of the requests as well.
    @Volatile private var link: Link? = null
    @Volatile private var problem: String? = null
    @Volatile private var server: HostServer? = null
    private var index = 0

    private val network = object : ConnectivityManager.NetworkCallback() {
        private var current: Network? = null

        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
            current = network
            use(tailscaleLink(properties.interfaceName, properties.linkAddresses.map { it.address }))
        }

        // A VPN that starts anew can be there before its old network is reported as lost.
        override fun onLost(network: Network) {
            if (network == current) use(null)
        }
    }

    // Tailscale makes its interface anew when its settings change, mostly under the same name, and
    // Android does not always say so. Sockets stay tied to the one before.
    private val look = object : Runnable {
        override fun run() {
            if (index != indexOf(link)) use(link)
            handler.postDelayed(this, 1000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        settings = HostSettings(this)
        log = accessLog(this)
        identity = Identity(File(filesDir, "certificate.der"))
        Password.replace(settings.password)
        viewing = Viewing(this, handler, Password, log, { link }, ::mayControl, ::refresh)
        routes = HostRoutes(::origins, Password, log, viewing) { name ->
            try {
                assets.open(name).use { it.readBytes() }
            } catch (_: FileNotFoundException) {
                null
            }
        }
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.channel), NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, id: Int): Int {
        // The consent is gone with the process, so Android need not start this again by itself.
        val consent = intent?.getParcelableExtra(CONSENT, Intent::class.java)
        if (consent != null) startForeground(NOTE, note(getString(R.string.state_waiting)), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        // Without a password nothing listens.
        if (consent == null || settings.password == null) { // "Stop" on the note comes here too.
            stopSelf()
            return START_NOT_STICKY
        }
        val starts = running == null
        running = this
        handler.post {
            viewing.share { getSystemService(MediaProjectionManager::class.java).getMediaProjection(Activity.RESULT_OK, consent) }
        }
        if (starts) {
            log.add("host-started", "version" to packageManager.getPackageInfo(packageName, 0).versionName!!)
            getSystemService(ConnectivityManager::class.java).registerNetworkCallback(
                NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(),
                network, handler,
            )
            handler.post(look)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (running === this) {
            running = null
            getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(network)
        }
        handler.post {
            server?.close()
            viewing.close()
            thread.quit() // Not "safely": what waits here, such as look, could start a server again.
        }
        thread.join(3000)
        onChange?.invoke()
        super.onDestroy()
    }

    /** Listens on this interface, or nowhere. */
    private fun use(next: Link?) {
        if (next == link && indexOf(next) == index && (server != null || next == null)) return
        // The interface is gone, and with it every socket that is tied to it.
        server?.close()
        server = null
        viewing.leave("network changed")
        link = next
        index = indexOf(next)
        problem = null
        if (next != null) {
            try {
                tls(next) // Now, so that the first viewer need not wait for a key.
                server = HostServer(next, { tls(next) }, routes::answer)
            } catch (e: IOException) {
                problem = e.message
            } catch (e: GeneralSecurityException) {
                problem = e.message
            } catch (e: ProviderException) { // The keystore's way to say that it could not make a key.
                problem = e.message
            }
        }
        refresh()
    }

    private fun indexOf(link: Link?) = link?.let { Os.if_nametoindex(it.name) } ?: 0

    private fun origins(): Set<String> = settings.origins.toSet() + listOfNotNull(link?.let(::ownOrigin))

    private fun ownOrigin(link: Link) = "https://${link.v4.hostAddress}:$PORT"

    /** Can make another certificate, which the app has to show before someone compares the two. */
    private fun tls(link: Link): SSLContext {
        val before = fingerprint
        return identity.tls(names(link)).also { if (fingerprint != before) onChange?.invoke() }
    }

    /** Whom the certificate is for. */
    private fun names(link: Link) = (settings.origins + ownOrigin(link)).map(::hostOf).distinct()

    /** After the user has set another password: nobody stays signed in. */
    internal fun passwordChanged() {
        Password.replace(settings.password)
        log.add("password-changed")
        handler.post(viewing::check)
    }

    private fun mayControl() = settings.control && InputService.running != null

    internal val state: String
        get() {
            val at = link
            val watcher = viewing.watchedBy
            return when {
                !viewing.sharing -> getString(R.string.state_not_shared)
                problem != null -> getString(R.string.state_problem, problem)
                at == null || server == null -> getString(R.string.state_waiting)
                watcher != null -> getString(if (mayControl()) R.string.state_controlled else R.string.state_watched, watcher)
                else -> getString(R.string.state_ready, ownOrigin(at))
            }
        }

    internal val fingerprint get() = identity.fingerprint

    private fun refresh() {
        if (running !== this) return
        getSystemService(NotificationManager::class.java).notify(NOTE, note(state))
        onChange?.invoke()
    }

    private fun note(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, HostActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 0, Intent(this, HostService::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_note)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_note), getString(R.string.stop), stop).build())
            .build()
    }

    internal companion object {
        const val CONSENT = "consent"

        @Volatile var running: HostService? = null
            private set

        /** Called on any thread when what the service says about itself has changed. */
        @Volatile var onChange: (() -> Unit)? = null

        /** After the user has allowed or forbidden control, in the app or in Android's settings. */
        fun controlChanged() {
            val host = running ?: return onChange?.invoke() ?: Unit
            host.handler.post {
                host.viewing.controlChanged()
                host.refresh()
            }
        }

        private var opened: AccessLog? = null

        /** One for the process, as two would write over each other. */
        @Synchronized fun accessLog(context: Context): AccessLog = opened ?: run {
            val file = File(context.filesDir, "access.log")
            val written = file.lastModified()
            AccessLog(file).also {
                opened = it
                noteEnd(context, it, written)
            }
        }

        /** Writes why the app ended the last time, unless the log has that already. */
        private fun noteEnd(context: Context, log: AccessLog, written: Long) {
            // What Android ends in the background was not sharing the screen.
            val last = context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(context.packageName, 0, 0)
                .firstOrNull { it.processName == context.packageName && it.importance <= RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE }
            if (last == null || last.timestamp <= written) return
            val at = Instant.ofEpochMilli(last.timestamp).truncatedTo(ChronoUnit.SECONDS).atZone(ZoneId.systemDefault()).toOffsetDateTime()
            // Only toString() has the names of the reasons.
            val reason = last.toString().substringAfter(" reason=").substringBefore(" status=")
            log.add("app-ended", "at" to at, "reason" to reason, "description" to last.description.orEmpty())
        }
    }
}
