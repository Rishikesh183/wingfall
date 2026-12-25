package app.wingfall

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

// Tailscale runs as an Android VPN. Any active VPN transport is treated as "Tailscale on";
// the laptop request itself still fails safely if another VPN is active instead.
@Suppress("DEPRECATION")
internal fun Context.tailscaleOn(): Boolean {
    val connectivity = getSystemService(ConnectivityManager::class.java) ?: return false
    return connectivity.allNetworks.any {
        connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
    }
}

// The address prefilled for the laptop, from local.properties (laptopUrl=...). Empty when unset.
internal val defaultLaptopUrl: String get() = BuildConfig.LAPTOP_URL

internal data class ClaudeLimits(val fiveHourPercent: Int, val weekPercent: Int)

// GET <base>/limits on the laptop adapter. Returns null when unknown or unreachable.
internal fun PlannerConfig.claudeLimits(): ClaudeLimits? {
    if (provider != ModelProvider.LAPTOP) return null
    val models = modelsEndpoint?.toString() ?: return null
    val connection = URL(models.removeSuffix("/models") + "/limits").openConnection() as HttpURLConnection
    return try {
        connection.connectTimeout = 5_000
        connection.readTimeout = 5_000
        connection.instanceFollowRedirects = false
        connection.setRequestProperty("Authorization", "Bearer $token")
        if (connection.responseCode != 200) return null
        val body = connection.inputStream.use { it.readBytes().decodeToString() }
        val json = JSONObject(body)
        if (!json.has("five_hour_pct") || !json.has("weekly_pct")) return null
        ClaudeLimits(json.getInt("five_hour_pct").coerceIn(0, 100), json.getInt("weekly_pct").coerceIn(0, 100))
    } catch (_: Exception) {
        null
    } finally {
        connection.disconnect()
    }
}
