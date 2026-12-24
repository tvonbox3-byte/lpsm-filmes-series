package com.lpsm.vod.data

import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

internal object ActivationExpiry {
    fun valid(value: String, now: Long): Boolean {
        if (value.isBlank()) return true
        val iso = value.trim().removeSuffix("Z")
        val format = when (iso.length) {
            10 -> "yyyy-MM-dd"
            16 -> "yyyy-MM-dd'T'HH:mm"
            19 -> "yyyy-MM-dd'T'HH:mm:ss"
            23 -> "yyyy-MM-dd'T'HH:mm:ss.SSS"
            else -> return false
        }
        return runCatching {
            SimpleDateFormat(format, Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
                isLenient = false
            }.parse(iso)!!.time > now
        }.getOrDefault(false)
    }
}
