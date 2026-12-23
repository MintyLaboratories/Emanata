package minty.emanata.theme

import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/**
 * Themes as JSON, for the user's own presets in settings and for export / import:
 * `{"format":"emanata-theme","version":1,"name":…,"light":{"keys":{"primary":"#RRGGBB",…},"fixed":{"md_primary":"#RRGGBB",…}},"dark":{…},"background":{…}}`.
 * A file may hold one mode only; the other is then made from it. A background that is a picture the user
 * added ([BackgroundImage.File]) travels in the file's `image_data`, in Base64.
 */
object ThemeJson {
    const val FORMAT = "emanata-theme"
    const val VERSION = 1
    private const val IMAGE_DATA = "image_data"

    /** "#RRGGBB" of [color], its alpha dropped. */
    fun hex(color: Int): String = "#%06X".format(color and 0xFFFFFF)

    /** The opaque color of "#RRGGBB" or "RRGGBB" (also "#RGB"), or null. */
    fun parseHex(text: String): Int? {
        val t = text.trim().removePrefix("#")
        val six = when {
            t.length == 3 && t.all(::isHex) -> t.map { "$it$it" }.joinToString("")
            t.length == 6 && t.all(::isHex) -> t
            else -> return null
        }
        return ThemePalette.opaque(six.toInt(16))
    }

    private fun isHex(c: Char) = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

    fun write(preset: ThemePreset, withId: Boolean = false): JSONObject = JSONObject().apply {
        put("format", FORMAT)
        put("version", VERSION)
        if (withId) put("id", preset.id)
        put("name", preset.name)
        preset.light?.let { put("light", palette(it)) }
        preset.dark?.let { put("dark", palette(it)) }
        preset.background?.let { put("background", it.toJson()) }
    }

    private fun palette(p: ThemePalette) = JSONObject().apply {
        put("keys", JSONObject().apply { for (key in ThemeKey.entries) put(key.id, hex(p[key])) })
        if (p.fixed.isNotEmpty()) put("fixed", JSONObject().apply { for ((role, color) in p.fixed.toSortedMap()) put(role.res, hex(color)) })
    }

    /** The theme in [json], with [id]; null when it is not a theme of this format or misses a key color. */
    fun read(json: JSONObject, id: String = json.optString("id")): ThemePreset? = runCatching {
        if (json.optString("format") != FORMAT || json.optInt("version", 0) !in 1..VERSION) return null
        val light = json.optJSONObject("light")?.let { palette(it) ?: return null }
        val dark = json.optJSONObject("dark")?.let { palette(it) ?: return null }
        if (light == null && dark == null) return null
        ThemePreset(id, json.optString("name").trim(), light, dark, background = ThemeBackground.of(json.optJSONObject("background")))
    }.getOrNull()

    private fun palette(json: JSONObject): ThemePalette? {
        val keys = json.optJSONObject("keys") ?: return null
        val colors = ThemeKey.entries.associateWith { parseHex(keys.optString(it.id)) ?: return null }
        val fixedJson = json.optJSONObject("fixed")
        val fixed = ThemeRole.entries.mapNotNull { role -> fixedJson?.optString(role.res)?.let(::parseHex)?.let { role to it } }.toMap()
        return ThemePalette(colors, fixed)
    }

    /** One theme as a file's text, with the [picture] its background shows, if any. */
    fun export(preset: ThemePreset, picture: ByteArray? = null): String = write(preset).apply {
        if (picture != null) put(IMAGE_DATA, Base64.getEncoder().encodeToString(picture))
    }.toString(2)

    /** The picture a theme file's [text] carries, as it is there; null for none. */
    fun picture(text: String): ByteArray? =
        runCatching { JSONObject(text).optString(IMAGE_DATA).takeIf { it.isNotEmpty() }?.let(Base64.getDecoder()::decode) }.getOrNull()

    /** The theme in a file's [text], or null. */
    fun import(text: String, id: String): ThemePreset? = runCatching { read(JSONObject(text), id) }.getOrNull()

    fun writeAll(presets: List<ThemePreset>): String = JSONArray().apply { presets.forEach { put(write(it, withId = true)) } }.toString()

    /** The presets stored by [writeAll]; ones unreadable or without an id are left out. */
    fun readAll(text: String): List<ThemePreset> {
        if (text.isBlank()) return emptyList()
        val array = runCatching { JSONArray(text) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { i -> array.optJSONObject(i)?.let { read(it) }?.takeIf { it.id.isNotEmpty() } }
    }
}
