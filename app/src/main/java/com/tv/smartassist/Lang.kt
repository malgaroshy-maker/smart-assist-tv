package com.tv.smartassist

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

/**
 * Per-decision UI language. The language the user spoke in (decision.language) drives every
 * string via a localized Context (createConfigurationContext); null falls back to the TV locale.
 */
object Lang {
    @Volatile
    var current: String? = null
        private set

    fun set(code: String?) {
        val c = code?.trim()?.lowercase(Locale.US)?.take(2).orEmpty()
        current = if (c.isEmpty()) null else c
    }

    fun isArabic(): Boolean = current == "ar"

    fun ctx(base: Context): Context {
        val code = current ?: return base
        if (code != "ar" && code != "en" && code != "fr") return base
        return try {
            val cfg = Configuration(base.resources.configuration)
            val loc = Locale(code)
            cfg.setLocale(loc)
            cfg.setLayoutDirection(loc)
            base.createConfigurationContext(cfg)
        } catch (_: Exception) {
            base
        }
    }

    /** Localized string for an explicit language code (independent of the global [current]). */
    fun strFor(base: Context, code: String?, id: Int, vararg args: Any): String {
        val c = code?.trim()?.lowercase(Locale.US)?.take(2).orEmpty()
        val ctx = if (c == "ar" || c == "en" || c == "fr") {
            try {
                val cfg = Configuration(base.resources.configuration)
                val loc = Locale(c)
                cfg.setLocale(loc)
                cfg.setLayoutDirection(loc)
                base.createConfigurationContext(cfg)
            } catch (_: Exception) {
                base
            }
        } else base
        return if (args.isEmpty()) ctx.getString(id) else ctx.getString(id, *args)
    }

    fun str(base: Context, id: Int, vararg args: Any): String {
        val c = ctx(base)
        return if (args.isEmpty()) c.getString(id) else c.getString(id, *args)
    }
}
