package de.glas.launcher

import android.content.Context
import android.content.pm.PackageManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.ssl.SSLSockets
import android.os.Build
import android.provider.Settings
import java.io.File
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket

/**
 * The Android side of [AdbWireless]: finds the changing ports of wireless debugging on this TV,
 * pairs with a code and runs shell commands. Used when the TV has no plain port 5555 (Android 11
 * and later, e.g. the TCL C8L with Android 14).
 */
object WirelessDebugging {
    private const val NAME = "Glas-Launcher@TV"
    private const val LOOPBACK = "127.0.0.1"

    /** Wireless debugging exists from Android 11 on. */
    fun available() = Build.VERSION.SDK_INT >= 30

    fun paired(ctx: Context) = available() && Prefs(ctx).adbPaired

    private fun identity(ctx: Context) = AdbWireless.Identity.load(File(File(ctx.filesDir, "adb"), "tls.key"))

    private fun exporter(socket: SSLSocket): ByteArray {
        val key = if (Build.VERSION.SDK_INT >= 31) {
            if (!SSLSockets.isSupportedSocket(socket)) throw SSLException("no TLS key export")
            SSLSockets.exportKeyingMaterial(socket, AdbWireless.EXPORT_LABEL, null, 64)
        } else {
            // Android 11 has the same function only inside its TLS library
            @Suppress("PrivateApi")
            Class.forName("com.android.org.conscrypt.Conscrypt")
                .getMethod("exportKeyingMaterial", SSLSocket::class.java, String::class.java, ByteArray::class.java, Int::class.javaPrimitiveType)
                .invoke(null, socket, AdbWireless.EXPORT_LABEL, null, 64) as ByteArray?
        }
        return key ?: throw SSLException("no TLS key export")
    }

    private fun wirelessOn(ctx: Context) =
        runCatching { Settings.Global.getInt(ctx.contentResolver, "adb_wifi_enabled", 0) == 1 }.getOrDefault(false)

    /** After pairing the launcher may switch wireless debugging on itself (it is off after a restart). */
    private fun maySwitchOn(ctx: Context) =
        ctx.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    sealed class PairResult {
        object Done : PairResult()
        object WrongCode : PairResult()
        object NoDialog : PairResult()
        class Failed(val reason: String) : PairResult()
    }

    /**
     * Pairs with the TV's "Pair device with pairing code" dialog, which must stay open meanwhile.
     * [port] is the one the dialog shows after the colon; without it the launcher looks for it.
     * Blocking, up to about half a minute.
     */
    fun pair(ctx: Context, code: String, port: Int?): PairResult {
        if (!available()) return PairResult.Failed(tr("Erst ab Android 11"))
        val digits = code.filter { it.isDigit() }
        if (digits.length != 6) return PairResult.WrongCode
        val id = identity(ctx)
        val ports = if (port != null) listOf(port) else {
            val found = discover(ctx, "_adb-tls-pairing._tcp", 4_000)
            found.ifEmpty { openPorts().filter { !AdbWireless.isConnectPort(LOOPBACK, it, 800) } }
        }
        if (ports.isEmpty()) return PairResult.NoDialog
        var result: PairResult = PairResult.NoDialog
        for (p in ports) {
            try {
                AdbWireless.pair(LOOPBACK, p, digits, id, NAME, ::exporter)
                Prefs(ctx).adbPaired = true
                // Lets the launcher switch wireless debugging back on after a restart of the TV
                runCatching { shell(ctx, listOf("pm grant ${ctx.packageName} android.permission.WRITE_SECURE_SETTINGS")) }
                return PairResult.Done
            } catch (e: AdbWireless.WrongCode) {
                result = PairResult.WrongCode
                if (port != null || ports.size == 1) break
            } catch (e: Exception) {
                if (port != null) result = PairResult.Failed(e.message ?: e.javaClass.simpleName)
            }
        }
        return result
    }

    /**
     * Runs the commands over wireless debugging. Null if the launcher isn't paired; then the caller
     * explains how to pair.
     */
    fun shell(ctx: Context, commands: List<String>): GoogleTv.Result? = session(ctx) { s ->
        for (command in commands) {
            val (code, out) = s.shell(command)
            if (code != 0) return@session GoogleTv.Result.Failed(out.trim().ifBlank { "Fehler $code" })
        }
        GoogleTv.Result.Done
    }

    /** Installs [apk] without a question on the TV. Null if the launcher isn't paired. */
    fun install(ctx: Context, apk: File): GoogleTv.Result? = session(ctx) { s ->
        val (code, out) = apk.inputStream().use {
            s.shell("cmd package install -r -S ${apk.length()}", it, apk.length(), timeout = 180_000)
        }
        if (code == 0 && out.contains("Success")) GoogleTv.Result.Done
        else GoogleTv.Result.Failed(out.trim().ifBlank { "Fehler $code" })
    }

    /** Opens a connection to wireless debugging, switching it on first if it is off and the launcher may. */
    private fun session(ctx: Context, block: (AdbWireless.Session) -> GoogleTv.Result): GoogleTv.Result? {
        if (!paired(ctx)) return null
        val prefs = Prefs(ctx)
        if (!wirelessOn(ctx)) {
            if (!maySwitchOn(ctx)) return GoogleTv.Result.WirelessOff
            runCatching { Settings.Global.putInt(ctx.contentResolver, "adb_wifi_enabled", 1) }
            // The TV needs a moment to start it, on a new port
            Thread.sleep(3_000)
            if (!wirelessOn(ctx)) return GoogleTv.Result.WirelessOff
        }
        val port = connectPort(ctx) ?: return GoogleTv.Result.WirelessOff
        return try {
            AdbWireless.Session.open(LOOPBACK, port, identity(ctx)).use(block)
        } catch (e: SSLException) {
            // The TV no longer knows the launcher (pairing removed, or another network)
            prefs.adbPaired = false
            GoogleTv.Result.PortClosed
        } catch (e: Exception) {
            prefs.adbTlsPort = 0
            GoogleTv.Result.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    /** The current connection port: the last one, else from the network announcement, else by trying. */
    private fun connectPort(ctx: Context): Int? {
        val prefs = Prefs(ctx)
        val last = prefs.adbTlsPort
        if (last > 0 && AdbWireless.isConnectPort(LOOPBACK, last)) return last
        val port = discover(ctx, "_adb-tls-connect._tcp", 3_000).firstOrNull { AdbWireless.isConnectPort(LOOPBACK, it) }
            ?: openPorts().firstOrNull { AdbWireless.isConnectPort(LOOPBACK, it, 800) }
        prefs.adbTlsPort = port ?: 0
        return port
    }

    /** Ports of this TV announced via mDNS (adb announces both of its ports this way). */
    private fun discover(ctx: Context, type: String, timeoutMs: Long): List<Int> {
        val nsd = ctx.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return emptyList()
        val own = ownAddresses()
        val found = java.util.Collections.synchronizedList(mutableListOf<NsdServiceInfo>())
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) { found.add(info) }
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        try {
            nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
            val end = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < end && found.isEmpty()) Thread.sleep(150)
            Thread.sleep(300)
        } catch (e: Exception) {
            return emptyList()
        } finally {
            runCatching { nsd.stopServiceDiscovery(listener) }
        }
        val ports = mutableListOf<Int>()
        for (info in found.toList()) {
            val latch = CountDownLatch(1)
            var resolved: NsdServiceInfo? = null
            @Suppress("DEPRECATION")
            runCatching {
                nsd.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) { latch.countDown() }
                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) { resolved = serviceInfo; latch.countDown() }
                })
            }
            latch.await(2, TimeUnit.SECONDS)
            val r = resolved ?: continue
            @Suppress("DEPRECATION")
            val host = r.host?.hostAddress
            if (host == null || host in own) ports.add(r.port)
        }
        return ports.distinct()
    }

    private fun ownAddresses(): Set<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }.toSet()
    }.getOrDefault(emptySet())

    /** Open ports on this TV in the range Android hands out to adb. Takes a few seconds. */
    private fun openPorts(): List<Int> {
        val pool = Executors.newFixedThreadPool(64)
        val open = java.util.concurrent.ConcurrentLinkedQueue<Int>()
        for (port in 32768..60999) pool.execute {
            runCatching { Socket().use { it.connect(InetSocketAddress(LOOPBACK, port), 300); open.add(port) } }
        }
        pool.shutdown()
        pool.awaitTermination(30, TimeUnit.SECONDS)
        pool.shutdownNow()
        return open.sorted()
    }
}
