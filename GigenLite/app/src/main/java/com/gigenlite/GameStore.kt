package com.gigenlite

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * مكتبة الألعاب. كل الألعاب هنا (داخل التطبيق) — مجلد assets/games (جاهزة مع التطبيق)
 * + مجلد files/games (ألعاب يضيفها المستخدم من بطاقة «إضافة لعبة»).
 * اللعبة = ملف HTML واحد، ومعلوماتها (الاسم/الوصف/الأيقونة/اللون) من وسوم <meta name="gl:..."> داخل الملف.
 */
class GameStore(private val ctx: Context) {
    val userDir: File = File(ctx.filesDir, "games").apply { mkdirs() }

    private val palette = listOf("#e8c15a", "#4aa3ff", "#ff7a3d", "#18e0a0", "#b36bff", "#ff5b8a")

    private fun meta(id: String, html: String, user: Boolean): JSONObject {
        fun tag(name: String): String? =
            Regex("<meta\\s+name=[\"']gl:$name[\"']\\s+content=[\"']([^\"']*)[\"']", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.get(1)?.trim()
        val title = Regex("<title>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(html)?.groupValues?.get(1)?.trim().takeUnless { it.isNullOrEmpty() } ?: id
        return JSONObject().apply {
            put("id", id)
            put("title", title)
            put("desc", tag("desc") ?: "")
            put("icon", tag("icon") ?: "🎮")
            put("color", tag("color") ?: palette[Math.abs(id.hashCode()) % palette.size])
            put("genre", tag("genre") ?: "لعبة")
            put("players", tag("players") ?: "1")
            put("user", user)
            put("url", if (user) "/user/$id.html" else "/assets/games/$id.html")
        }
    }

    fun listJson(): String {
        val arr = JSONArray()
        try {
            ctx.assets.list("games")?.filter { it.endsWith(".html") }?.sorted()?.forEach { f ->
                val html = ctx.assets.open("games/$f").bufferedReader(Charsets.UTF_8).use { it.readText() }
                arr.put(meta(f.removeSuffix(".html"), html, false))
            }
        } catch (_: Exception) { }
        userDir.listFiles { f -> f.isFile && f.name.endsWith(".html") }?.sortedBy { it.name }?.forEach { f ->
            try { arr.put(meta(f.name.removeSuffix(".html"), f.readText(Charsets.UTF_8), true)) } catch (_: Exception) { }
        }
        return arr.toString()
    }

    /** يستورد ملف لعبة (HTML) ويرجع اسمها، أو null لو الملف غير صالح */
    fun import(uri: Uri): String? {
        var display = "game"
        ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (i >= 0 && c.moveToFirst()) display = c.getString(i) ?: display
        }
        val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
        // رفعنا السقف إلى 200 ميجا (كان 30) — هذا فقط حارس أمان ضد نفاد الذاكرة، وليس حد تصميم.
        if (bytes.size > 200 * 1024 * 1024) return null
        val text = String(bytes, Charsets.UTF_8)
        if (!Regex("<(html|canvas|script)", RegexOption.IGNORE_CASE).containsMatchIn(text)) return null
        var base = display.removeSuffix(".html").removeSuffix(".htm")
            .replace(Regex("[^A-Za-z0-9_\\-]"), "-").trim('-').lowercase()
        if (base.isEmpty()) base = "game-" + System.currentTimeMillis()
        var id = base
        var n = 2
        while (File(userDir, "$id.html").exists() || ctx.assets.list("games")?.contains("$id.html") == true) id = "$base-${n++}"
        File(userDir, "$id.html").writeBytes(bytes)
        return id
    }

    fun delete(id: String): Boolean {
        val f = File(userDir, "$id.html")
        return f.canonicalPath.startsWith(userDir.canonicalPath + File.separator) && f.delete()
    }
}
