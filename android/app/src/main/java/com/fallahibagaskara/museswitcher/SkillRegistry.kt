package com.fallahibagaskara.museswitcher

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.UUID

enum class LocalSkillScope(val label: String) {
    GLOBAL("Global"), ACCOUNT("Per account"), GROUP_CHAT("Group chat"), MANUAL("Manual")
}

data class LocalSkill(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val slug: String,
    val description: String = "",
    val content: String,
    val enabled: Boolean = false,
    val scope: LocalSkillScope = LocalSkillScope.MANUAL,
    val targetId: String? = null,
    val source: String = "created",
    val revision: Int = 1,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = createdAt
) {
    fun eligible(accountId: String? = null, groupId: String? = null): Boolean = enabled && when (scope) {
        LocalSkillScope.GLOBAL -> accountId != null || groupId != null
        LocalSkillScope.ACCOUNT -> accountId != null && targetId == accountId
        LocalSkillScope.GROUP_CHAT -> groupId != null && targetId == groupId
        LocalSkillScope.MANUAL -> accountId != null || groupId != null
    }

    fun json() = JSONObject().apply {
        put("id", id); put("name", name); put("slug", slug)
        put("description", description); put("content", content); put("enabled", enabled)
        put("scope", scope.name); targetId?.let { put("targetId", it) }
        put("source", source); put("revision", revision)
        put("createdAt", createdAt); put("updatedAt", updatedAt)
    }

    companion object {
        fun fromJson(o: JSONObject) = LocalSkill(
            id = o.getString("id"), name = o.getString("name"), slug = o.getString("slug"),
            description = o.optString("description"), content = o.getString("content"),
            enabled = o.optBoolean("enabled", false),
            scope = LocalSkillScope.valueOf(o.getString("scope")),
            targetId = o.optString("targetId").ifBlank { null },
            source = o.optString("source", "created"), revision = o.optInt("revision", 1),
            createdAt = o.optLong("createdAt", 0), updatedAt = o.optLong("updatedAt", 0)
        )
    }
}

/** Local instructions only. No execution engine, tool permissions, networking,
 *  cookies or external skill control. Storage is intentionally separate from
 *  account and group JSON and the legacy cookie backup formats. */
class SkillRegistry(context: Context) {
    private val file = AtomicFile(File(context.filesDir, "local-skills-v1.json"))
    private var records = emptyList<LocalSkill>()
    var loadFailed = false
        private set
    val all: List<LocalSkill> get() = records.toList()

    init {
        try {
            if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) {
                val root = JSONObject(file.readFully().toString(Charsets.UTF_8))
                require(root.getInt("schemaVersion") == 1)
                val array = root.getJSONArray("skills")
                require(array.length() <= MAX_RECORDS)
                records = (0 until array.length()).map { LocalSkill.fromJson(array.getJSONObject(it)) }
                require(records.all { valid(it) } && records.map { it.id }.distinct().size == records.size &&
                    records.map { it.slug }.distinct().size == records.size)
            }
        } catch (_: Exception) {
            loadFailed = true // never overwrite an unreadable registry
        }
    }

    private fun valid(skill: LocalSkill) =
        skill.id.isNotBlank() && skill.name.isNotBlank() && skill.name.length <= 80 &&
            skill.slug.matches(Regex("[a-z0-9][a-z0-9-]{0,79}")) &&
            skill.description.length <= 500 && skill.content.isNotBlank() &&
            skill.content.toByteArray(Charsets.UTF_8).size <= MAX_CONTENT_BYTES &&
            (skill.scope !in setOf(LocalSkillScope.ACCOUNT, LocalSkillScope.GROUP_CHAT) ||
                !skill.targetId.isNullOrBlank())

    fun save(skill: LocalSkill): Boolean {
        if (!valid(skill)) return false
        if (records.any { it.id != skill.id && it.slug == skill.slug }) return false
        val index = records.indexOfFirst { it.id == skill.id }
        val next = records.toMutableList()
        if (index >= 0) next[index] = skill else next.add(skill)
        return persist(next)
    }

    fun remove(id: String): Boolean = persist(records.filter { it.id != id })

    fun uniqueSlug(name: String, existingId: String? = null): String {
        val base = name.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "-")
            .trim('-').take(62).ifBlank { "skill" }
        var candidate = base
        var suffix = 2
        while (records.any { it.id != existingId && it.slug == candidate }) candidate = "$base-${suffix++}"
        return candidate
    }

    /** One-way, explicit copy from old group snippets; never alter groups.
     *  Stable IDs make repeated imports idempotent. */
    fun importGroupCopies(groups: List<GroupChatGroup>): Boolean {
        val next = records.toMutableList()
        for (group in groups) for (skill in group.skills) {
            val id = UUID.nameUUIDFromBytes("group:${group.id}:${skill.id}".toByteArray()).toString()
            if (next.any { it.id == id } || skill.content.isBlank()) continue
            val name = skill.name.ifBlank { "Group skill" }.take(80)
            var slug = uniqueSlug(name)
            var i = 2
            val base = slug
            while (next.any { it.slug == slug }) slug = "$base-${i++}"
            val copy = LocalSkill(id = id, name = name, slug = slug,
                description = skill.description.take(500), content = skill.content,
                enabled = skill.enabled, scope = LocalSkillScope.GROUP_CHAT,
                targetId = group.id, source = "legacy-group")
            if (!valid(copy)) return false
            next.add(copy)
        }
        return persist(next)
    }

    private fun persist(next: List<LocalSkill>): Boolean {
        if (loadFailed || next.size > MAX_RECORDS) return false
        var out: FileOutputStream? = null
        return try {
            val data = JSONObject().apply {
                put("schemaVersion", 1)
                put("skills", JSONArray().also { array -> next.forEach { array.put(it.json()) } })
            }.toString().toByteArray(Charsets.UTF_8)
            if (data.size > MAX_REGISTRY_BYTES) return false
            val stream = file.startWrite()
            out = stream
            stream.write(data)
            file.finishWrite(stream)
            records = next.toList()
            true
        } catch (_: Exception) {
            out?.let { file.failWrite(it) }
            false
        }
    }

    companion object {
        const val MAX_CONTENT_BYTES = 64 * 1024
        private const val MAX_REGISTRY_BYTES = 4 * 1024 * 1024
        private const val MAX_RECORDS = 250
        const val MAX_IMPORT_BYTES = MAX_CONTENT_BYTES + 4096

        fun readUtf8(input: InputStream, limit: Int): String {
            val buffer = java.io.ByteArrayOutputStream()
            val chunk = ByteArray(4096)
            while (true) {
                val n = input.read(chunk)
                if (n < 0) break
                require(buffer.size() + n <= limit)
                buffer.write(chunk, 0, n)
            }
            return Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(buffer.toByteArray())).toString()
        }

        /** Minimal, deliberately non-executing SKILL.md subset. Unknown
         *  metadata is ignored; unsupported multiline metadata is rejected.
         *  JSON-quoted scalar strings are valid YAML, and round-trip exactly. */
        fun parseMarkdown(markdown: String): Triple<String, String, String> {
            require(markdown.toByteArray(Charsets.UTF_8).size <= MAX_IMPORT_BYTES)
            val normalized = markdown.removePrefix("\uFEFF").replace("\r\n", "\n")
            require(!normalized.contains('\u0000'))
            var name = ""
            var description = ""
            var body = normalized
            if (normalized.startsWith("---\n")) {
                val lines = normalized.split('\n')
                val end = (1 until lines.size).firstOrNull { lines[it] == "---" }
                    ?: throw IllegalArgumentException("Unclosed metadata")
                val seen = mutableSetOf<String>()
                for (line in lines.subList(1, end)) {
                    if (line.isBlank() || line.trimStart().startsWith("#")) continue
                    val c = line.indexOf(':')
                    require(c > 0 && line.first().isLetter())
                    val key = line.substring(0, c).trim()
                    require(seen.add(key))
                    val raw = line.substring(c + 1).trim()
                    require(raw !in listOf("|", ">", "|-", ">-", "|+", ">+"))
                    if (key != "name" && key != "description") continue
                    val value = when {
                        raw.startsWith('"') -> (JSONTokener(raw).nextValue() as? String)
                            ?: throw IllegalArgumentException("Expected text")
                        raw.startsWith('\'') -> {
                            require(raw.endsWith('\'') && raw.length >= 2)
                            raw.substring(1, raw.lastIndex).replace("''", "'")
                        }
                        else -> raw
                    }
                    if (key == "name") name = value else description = value
                }
                body = lines.drop(end + 1).joinToString("\n").removePrefix("\n")
            }
            require(body.isNotBlank() && body.toByteArray(Charsets.UTF_8).size <= MAX_CONTENT_BYTES)
            require(name.length <= 80 && description.length <= 500)
            return Triple(name.ifBlank { "Imported skill" }, description, body)
        }

        fun exportMarkdown(skill: LocalSkill): String =
            "---\nname: ${JSONObject.quote(skill.name)}\ndescription: ${JSONObject.quote(skill.description)}\n---\n\n${skill.content}"
    }
}
