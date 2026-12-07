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
    private val pricesFile: File = File(ctx.filesDir, "prices.json")

    private val palette = listOf("#e8c15a", "#4aa3ff", "#ff7a3d", "#18e0a0", "#b36bff", "#ff5b8a")

    // بيانات افتراضية للألعاب المدمجة التي لا تحتوي على وسوم gl:* أو gigen-*.
    // تبقى وسوم الملف هي المصدر الأول متى توفرت.
    private data class GameDefaults(
        val category: String, val genre: String, val icon: String,
        val color: String, val desc: String, val players: String = "1"
    )
    private val gameDefaults = mapOf(
        "ash-and-iron" to GameDefaults("adventure", "مغامرة", "⚔️", "#a66a36", "مغامرة وبقاء في عالم الحديد والرماد."),
        "battle-champions" to GameDefaults("fighting", "قتال", "🥊", "#d63a5a", "واجه الأبطال في معارك وتحديات."),
        "jary-alwohoosh" to GameDefaults("arcade", "أركيد", "🐺", "#6b3df0", "تحديات جري ومراوغة الوحوش."),
        "last-command" to GameDefaults("strategy", "استراتيجية", "🛡️", "#6a74c8", "خطط لتحسم المواجهة في الأمر الأخير."),
        "mile-zero" to GameDefaults("adventure", "مغامرة", "🧭", "#2fae6b", "رحلة طويلة تبدأ من نقطة الصفر."),
        "neon-snake" to GameDefaults("arcade", "أركيد", "🐍", "#18e0a0", "نسخة أركيد سريعة من لعبة الثعبان."),
        "pong-arena" to GameDefaults("sports", "رياضة", "🏓", "#e0a020", "مواجهات تنس الطاولة في الحلبة."),
        "someone-is-watching" to GameDefaults("horror", "رعب", "👁️", "#7a2f8f", "تجربة رعب وغموض."),
        "star-drift" to GameDefaults("racing", "سباق", "🚀", "#4aa3ff", "انجراف وسباق بين النجوم.")
    )

    /** الأسعار: يحددها صاحب الجهاز بنفسه من الواجهة (مو من اللعبة نفسها). 0 أو غير موجودة = مجانية.
     *  هذا تسعير/كتالوج محلي فقط — ما فيه دفع إلكتروني حقيقي ولا قفل وصول. */
    private fun loadPrices(): JSONObject =
        try { if (pricesFile.exists()) JSONObject(pricesFile.readText(Charsets.UTF_8)) else JSONObject() }
        catch (_: Exception) { JSONObject() }

    fun setPrice(id: String, price: Double) {
        val p = loadPrices()
        if (price > 0) p.put(id, price) else p.remove(id)
        try { pricesFile.writeText(p.toString(), Charsets.UTF_8) } catch (_: Exception) { }
    }

    private fun meta(id: String, html: String, user: Boolean, prices: JSONObject): JSONObject {
        fun tag(name: String): String? =
            Regex("<meta\\s+name=[\\\"']gl:$name[\\\"']\\s+content=[\\\"']([^\\\"']*)[\\\"']", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.get(1)?.trim()
        val defaults = gameDefaults[id]
        val title = Regex("<title>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(html)?.groupValues?.get(1)?.trim().takeUnless { it.isNullOrEmpty() } ?: id
        return JSONObject().apply {
            put("id", id)
            put("title", title)
            put("desc", tag("desc") ?: defaults?.desc ?: "")
            put("icon", tag("icon") ?: defaults?.icon ?: "🎮")
            put("color", tag("color") ?: defaults?.color ?: palette[Math.abs(id.hashCode()) % palette.size])
            put("genre", tag("genre") ?: defaults?.genre ?: "لعبة")
            put("category", tag("category") ?: defaults?.category ?: "other")
            put("players", tag("players") ?: defaults?.players ?: "1")
            put("user", user)
            put("url", if (user) "/user/$id.html" else "/assets/games/$id.html")
            val pr = prices.optDouble(id, 0.0)
            put("price", if (pr > 0) pr else JSONObject.NULL)
        }
    }

    fun listJson(): String {
        val arr = JSONArray()
        val prices = loadPrices()
        try {
            ctx.assets.list("games")?.filter { it.endsWith(".html") }?.sorted()?.forEach { f ->
                val html = ctx.assets.open("games/$f").bufferedReader(Charsets.UTF_8).use { it.readText() }
                arr.put(meta(f.removeSuffix(".html"), html, false, prices))
            }
        } catch (_: Exception) { }
        userDir.listFiles { f -> f.isFile && f.name.endsWith(".html") }?.sortedBy { it.name }?.forEach { f ->
            try { arr.put(meta(f.name.removeSuffix(".html"), f.readText(Charsets.UTF_8), true, prices)) } catch (_: Exception) { }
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
        val ok = f.canonicalPath.startsWith(userDir.canonicalPath + File.separator) && f.delete()
        if (ok) setPrice(id, 0.0)
        return ok
    }
}
