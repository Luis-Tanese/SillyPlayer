package dev.sillyplayer.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import java.io.File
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

    private fun customLocalesDir(context: Context): File = File(context.filesDir, "locales")

    private fun readMeta(text: String): Pair<String?, String?> =
        runCatching {
            val meta = JsonCodec.parseToJsonElement(text).jsonObject["_meta"]?.jsonObject ?: return@runCatching null to null
            meta["name"]?.jsonPrimitive?.content to meta["nativeName"]?.jsonPrimitive?.content
        }.getOrDefault(null to null)

    fun languages(context: Context): List<LanguageOption> {
        val base =
            runCatching {
                val raw = context.assets.open("i18n/languages.json").bufferedReader().use { it.readText() }
                JsonCodec.decodeFromString<List<LanguageOption>>(raw)
            }.getOrDefault(
                listOf(
                    LanguageOption("system", "System default", "System default"),
                    LanguageOption("en", "English", "English"),
                )
            )
        val merged = linkedMapOf<String, LanguageOption>()
        for (opt in base) merged[opt.code.lowercase()] = opt
        val customDir = customLocalesDir(context)
        if (customDir.isDirectory) {
            customDir.listFiles { f -> f.isFile && f.name.endsWith(".json", ignoreCase = true) }
                ?.sortedBy { it.name.lowercase() }
                ?.forEach { file ->
                    val code = normalizeTag(file.nameWithoutExtension).replace(Regex("[^A-Za-z0-9-]"), "")
                    if (code.isEmpty() || code.equals("system", true) || code.equals("languages", true)) return@forEach
                    val raw = runCatching { file.readText() }.getOrNull() ?: return@forEach
                    val (name, nativeName) = readMeta(raw)
                    if (!merged.containsKey(code.lowercase())) {
                        val display = name?.takeIf { it.isNotBlank() } ?: code
                        merged[code.lowercase()] = LanguageOption(code, display, nativeName?.takeIf { it.isNotBlank() } ?: display)
                    }
                }
        }
        return merged.values.toList()
    }

    fun importLocale(context: Context, uri: Uri): Result<LanguageOption> = runCatching {
        val maxBytes = 2 * 1024 * 1024
        val displayName =
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            } ?: uri.lastPathSegment.orEmpty()
        val baseName = displayName.substringAfterLast('/').substringBeforeLast('.', displayName)
        val code = normalizeTag(baseName).replace(Regex("[^A-Za-z0-9-]"), "")
        require(code.isNotEmpty() && code.length <= 32 && !code.equals("system", true) && !code.equals("languages", true)) {
            "Name the file after a language code, like fr.json or pt-BR.json"
        }
        val bytes =
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16384)
                var total = 0
                while (true) {
                    val n = stream.read(buf)
                    if (n < 0) break
                    total += n
                    require(total <= maxBytes) { "Locale file exceeds 2 MiB limit" }
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            } ?: error("Could not read selected locale file")
        val text = bytes.toString(Charsets.UTF_8)
        val entries = parseCatalogJson(text)
        require(entries.isNotEmpty()) { "Locale file must be a valid JSON object with translation strings" }
        val dir = customLocalesDir(context).apply { mkdirs() }
        val target = File(dir, "$code.json")
        val temp = File(dir, "$code.json.tmp")
        temp.writeBytes(bytes)
        if (!temp.renameTo(target)) {
            target.writeBytes(bytes)
            temp.delete()
        }
        val (name, nativeName) = readMeta(text)
        val display = name?.takeIf { it.isNotBlank() } ?: code
        LanguageOption(code, display, nativeName?.takeIf { it.isNotBlank() } ?: display)
    }

    fun load(context: Context, requestedLanguage: String): I18nStrings {
        val langs = languages(context)
        val available = langs.map { it.code }.filter { !it.equals("system", ignoreCase = true) }
        val resolved = resolveLanguageCode(requestedLanguage, Locale.getDefault().toLanguageTag(), available)
        fun readCatalog(code: String): Map<String, String> {
            val bundled =
                runCatching {
                    context.assets.open("i18n/$code.json").bufferedReader().use { parseCatalogJson(it.readText()) }
                }.getOrDefault(emptyMap())
            val customFile = File(customLocalesDir(context), "$code.json")
            val custom =
                if (customFile.isFile) runCatching { parseCatalogJson(customFile.readText()) }.getOrDefault(emptyMap())
                else emptyMap()
            return if (custom.isEmpty()) bundled else bundled + custom
        }
        val en = readCatalog("en")
        val target = if (resolved.equals("en", ignoreCase = true)) en else readCatalog(resolved)
        val base =
            if ('-' in resolved) readCatalog(resolved.substringBefore('-'))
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
