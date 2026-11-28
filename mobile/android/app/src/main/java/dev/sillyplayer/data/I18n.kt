package dev.sillyplayer.data

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import java.util.Locale
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@Serializable
data class LanguageOption(
    val code: String,
    val name: String,
    val nativeName: String = name,
)

class I18nStrings(
    val language: String,
    val resolved: String,
    private val entries: Map<String, String>,
    private val fallback: Map<String, String>,
) {
    fun t(key: String, vararg args: Pair<String, Any?>): String {
        val raw = entries[key] ?: fallback[key] ?: key
        if (args.isEmpty()) return raw
        var out = raw
        for ((name, value) in args) {
            out = out.replace("{$name}", value?.toString().orEmpty())
        }
        return out
    }

    companion object {
        val EMPTY = I18nStrings("system", "en", emptyMap(), emptyMap())
    }
}

val LocalStrings = compositionLocalOf { I18nStrings.EMPTY }

@Composable
fun tr(key: String, vararg args: Pair<String, Any?>): String =
    LocalStrings.current.t(key, *args)

object I18nCatalog {
    fun normalizeTag(raw: String): String = raw.trim().replace('_', '-')

    fun resolveLanguageCode(
        requested: String,
        systemLocaleTag: String,
        availableCodes: List<String>,
    ): String {
        fun match(tag: String): String? {
            val clean = normalizeTag(tag)
            if (clean.isEmpty()) return null
            availableCodes.firstOrNull { it.equals(clean, ignoreCase = true) }?.let { return it }
            val base = clean.substringBefore('-')
            if (base.isNotEmpty()) {
                availableCodes.firstOrNull { it.equals(base, ignoreCase = true) }?.let { return it }
            }
            return null
        }
        val req = normalizeTag(requested)
        if (req.isNotEmpty() && !req.equals("system", ignoreCase = true)) {
            match(req)?.let { return it }
        }
        match(systemLocaleTag)?.let { return it }
        return "en"
    }

    fun parseCatalogJson(text: String): Map<String, String> =
        runCatching {
            val obj: JsonObject = JsonCodec.parseToJsonElement(text).jsonObject
            buildMap {
                for ((k, v) in obj) {
                    if (k == "_meta") continue
                    if (v is JsonPrimitive && v.isString) put(k, v.content)
                }
            }
        }.getOrDefault(emptyMap())

    fun languages(context: Context): List<LanguageOption> =
        runCatching {
            val raw = context.assets.open("i18n/languages.json").bufferedReader().use { it.readText() }
            JsonCodec.decodeFromString<List<LanguageOption>>(raw)
        }.getOrDefault(
            listOf(
                LanguageOption("system", "System default", "System default"),
                LanguageOption("en", "English", "English"),
            )
        )

    fun load(context: Context, requestedLanguage: String): I18nStrings {
        val langs = languages(context)
        val available = langs.map { it.code }.filter { !it.equals("system", ignoreCase = true) }
        val resolved = resolveLanguageCode(requestedLanguage, Locale.getDefault().toLanguageTag(), available)
        fun readAsset(code: String): Map<String, String> =
            runCatching {
                context.assets.open("i18n/$code.json").bufferedReader().use { parseCatalogJson(it.readText()) }
            }.getOrDefault(emptyMap())
        val en = readAsset("en")
        val target = if (resolved.equals("en", ignoreCase = true)) en else readAsset(resolved)
        val base =
            if ('-' in resolved) readAsset(resolved.substringBefore('-'))
            else emptyMap()
        val mergedFallback = if (base.isEmpty()) en else en + base
        return I18nStrings(
            language = normalizeTag(requestedLanguage).ifEmpty { "system" },
            resolved = resolved,
            entries = target,
            fallback = mergedFallback,
        )
    }
}
