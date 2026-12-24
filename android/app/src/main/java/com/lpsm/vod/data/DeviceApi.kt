package com.lpsm.vod.data

import android.content.Context
import android.provider.Settings
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

object DeviceApi {
    private const val DEFAULT_BACKEND = "https://lpsm-filmes-series-backend.onrender.com"
    private const val REMOTE_BACKEND_FILE = "https://raw.githubusercontent.com/tvonbox3-byte/lpsm-filmes-series/main/backend-url.txt"
    private const val CACHE_MS = 24 * 60 * 60 * 1000L
    private const val ACTIVATION_FALLBACK_MS = 7L * 24L * 60L * 60L * 1000L

    data class Activation(
        val active: Boolean,
        val message: String,
        val name: String = "",
        val expiresAt: String = "",
        val sourceKey: String = ""
    )

    private const val DEVICE_ID_PREFS = "lpsm_device_identity_v1"
    private const val DEVICE_ID_KEY = "stable_mac"

    private fun legacyDeviceCode(context: Context): String {
        // Mantém exatamente o mesmo cálculo usado nas versões antigas.
        // Assim, a atualização para 1.8.4 NÃO troca o MAC já conhecido pelo painel.
        val androidId =
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ANDROID_ID
            ) ?: "lpsm-vod-device"

        val digest =
            MessageDigest.getInstance("SHA-256")
                .digest(androidId.toByteArray())

        val raw =
            digest.take(6)
                .joinToString("") { "%02X".format(it) }

        return raw.chunked(2).joinToString(":")
    }

    fun deviceCode(context: Context): String {
        val prefs =
            context.getSharedPreferences(
                DEVICE_ID_PREFS,
                Context.MODE_PRIVATE
            )

        val saved =
            prefs.getString(DEVICE_ID_KEY, "")
                .orEmpty()
                .uppercase()

        if (
            saved.matches(
                Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$")
            )
        ) {
            return saved
        }

        // Na primeira abertura desta versão, congela o MAC que o app já usava.
        val stable = legacyDeviceCode(context)

        // commit() é proposital aqui: queremos garantir que o identificador
        // esteja gravado antes de qualquer chamada ao painel.
        prefs.edit()
            .putString(DEVICE_ID_KEY, stable)
            .commit()

        return stable
    }

    fun backendUrl(context: Context): String {
        val p = context.getSharedPreferences("backend", Context.MODE_PRIVATE)
        val saved = p.getString("url", null)
        val savedAt = p.getLong("savedAt", 0L)
        if (!saved.isNullOrBlank() && System.currentTimeMillis() - savedAt < CACHE_MS) return saved

        val remote = try {
            val c = URL(REMOTE_BACKEND_FILE).openConnection() as HttpURLConnection
            c.connectTimeout = 3000
            c.readTimeout = 3000
            c.setRequestProperty("User-Agent", "LPSM-VOD/1.8.4")
            val text = c.inputStream.bufferedReader().use { it.readText().trim() }.trimEnd('/')
            if (text.startsWith("https://") || text.startsWith("http://")) text else null
        } catch (_: Exception) { null }

        val result = remote ?: saved ?: DEFAULT_BACKEND
        p.edit().putString("url", result).putLong("savedAt", System.currentTimeMillis()).apply()
        return result
    }

    fun invalidate(context: Context) {
        context.getSharedPreferences("activation", Context.MODE_PRIVATE).edit().clear().apply()
    }

    private fun cachedActivation(context: Context): Activation? {
        val p = context.getSharedPreferences("activation", Context.MODE_PRIVATE)
        val at = p.getLong("savedAt", 0L)
        val now = System.currentTimeMillis()
        if (now - at !in 0L..ACTIVATION_FALLBACK_MS) return null
        if (!ActivationExpiry.valid(p.getString("expiresAt", "").orEmpty(), now)) return null
        if (!p.getBoolean("active", false)) return null
        return Activation(
            active = true,
            message = "Usando ativação salva",
            name = p.getString("name", "") ?: "",
            expiresAt = p.getString("expiresAt", "") ?: "",
            sourceKey = p.getString("sourceKey", "").orEmpty()
        )
    }


    fun fastCachedActivation(context: Context): Activation? = cachedActivation(context)

    private fun saveActivation(context: Context, a: Activation) {
        if (!a.active) return invalidate(context)
        context.getSharedPreferences("activation", Context.MODE_PRIVATE).edit()
            .putBoolean("active", true)
            .putString("name", a.name)
            .putString("expiresAt", a.expiresAt)
            .putString("sourceKey", a.sourceKey)
            .putLong("savedAt", System.currentTimeMillis())
            .apply()
    }

    fun fetchActivation(context: Context): Activation {
        try {
            val mac = deviceCode(context)
            val url = "${backendUrl(context)}/api/device/config?mac=${URLEncoder.encode(mac, "UTF-8")}" 
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 8000
            c.readTimeout = 15000
            c.setRequestProperty("Accept", "application/json")
            c.setRequestProperty("User-Agent", "LPSM-VOD/1.8.4")

            val code = c.responseCode
            if (code == 401 || code == 403) {
                invalidate(context)
                return Activation(false, "Acesso negado pelo painel.")
            }
            if (code !in 200..299) throw java.io.IOException("Painel indisponível")
            val body = c.inputStream
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            val root = JSONObject(body.ifBlank { "{}" })
            if (!root.has("active")) throw java.io.IOException("Resposta inválida do painel")
            val source = root.optString("sourceUrl")
            val result = Activation(
                active = root.optBoolean("active", false),
                message = root.optString("message", if (root.optBoolean("active", false)) "Ativado" else "Aguardando ativação no painel."),
                name = root.optString("name"),
                expiresAt = root.optString("expiresAt"),
                sourceKey = if (source.isBlank()) "" else MessageDigest.getInstance("SHA-256")
                    .digest(source.toByteArray()).joinToString("") { "%02x".format(it) }
            )
            saveActivation(context, result)
            return result
        } catch (e: Exception) {
            return cachedActivation(context) ?: throw e
        }
    }

    fun heartbeat(context: Context) {
        try {
            val endpoint = URL("${backendUrl(context)}/api/device/presence")
            val c = endpoint.openConnection() as HttpURLConnection
            c.requestMethod = "POST"
            c.doOutput = true
            c.connectTimeout = 4000
            c.readTimeout = 4000
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("User-Agent", "LPSM-VOD/1.8.4")
            val payload = JSONObject().put("mac", deviceCode(context)).toString().toByteArray()
            c.outputStream.use { it.write(payload) }
            (if (c.responseCode in 200..299) c.inputStream else c.errorStream)?.close()
        } catch (_: Exception) { }
    }
}
