package dev.armbat

import org.json.JSONObject

/**
 * Fase 2 do port do Glide: um setting tipado por linha de módulo.
 *
 * O Glide tem `BooleanSetting`, `NumberSetting`, `ModeSetting`,
 * `ColorSetting`, `KeybindSetting` e afins; aqui a mesma ideia vira um
 * modelo único que sabe se descrever, guardar valor e voltar ao padrão.
 * A tela de módulo só pergunta o tipo e monta o controle certo -- sem uma
 * linha artesanal por mod.
 */
sealed class LenixSetting(
    val id: String,
    val label: String,
    val description: String = "",
) {
    abstract fun isDefault(): Boolean
    abstract fun reset()
    abstract fun writeTo(json: JSONObject)
    abstract fun readFrom(json: JSONObject)

    /** Texto curto do valor atual, para o resumo no cartão do módulo. */
    abstract fun summary(): String
}

class LenixBoolSetting(
    id: String,
    label: String,
    description: String = "",
    private val fallback: Boolean = false,
) : LenixSetting(id, label, description) {

    var value: Boolean = fallback

    override fun isDefault(): Boolean = value == fallback
    override fun reset() { value = fallback }
    override fun writeTo(json: JSONObject) { json.put(id, value) }
    override fun readFrom(json: JSONObject) { value = json.optBoolean(id, fallback) }
    override fun summary(): String = if (value) "ligado" else "desligado"
}

class LenixNumberSetting(
    id: String,
    label: String,
    description: String = "",
    private val fallback: Float = 0f,
    val min: Float = 0f,
    val max: Float = 100f,
    val step: Float = 1f,
    val unit: String = "",
) : LenixSetting(id, label, description) {

    var value: Float = fallback

    override fun isDefault(): Boolean = value == fallback
    override fun reset() { value = fallback }
    override fun writeTo(json: JSONObject) { json.put(id, value.toDouble()) }

    override fun readFrom(json: JSONObject) {
        value = json.optDouble(id, fallback.toDouble()).toFloat().coerceIn(min, max)
    }

    override fun summary(): String {
        val number = if (step >= 1f) value.toInt().toString() else "%.1f".format(value)
        return "$number$unit"
    }
}

class LenixModeSetting(
    id: String,
    label: String,
    description: String = "",
    val modes: List<String>,
    private val fallback: Int = 0,
) : LenixSetting(id, label, description) {

    var index: Int = fallback

    val value: String get() = modes.getOrElse(index) { modes.firstOrNull() ?: "" }

    override fun isDefault(): Boolean = index == fallback
    override fun reset() { index = fallback }
    override fun writeTo(json: JSONObject) { json.put(id, index) }
    override fun readFrom(json: JSONObject) { index = json.optInt(id, fallback).coerceIn(0, modes.size - 1) }
    override fun summary(): String = value
}

class LenixColorSetting(
    id: String,
    label: String,
    description: String = "",
    private val fallback: Int = 0,
) : LenixSetting(id, label, description) {

    /** 0 significa "usar o accent do tema". */
    var value: Int = fallback

    override fun isDefault(): Boolean = value == fallback
    override fun reset() { value = fallback }
    override fun writeTo(json: JSONObject) { json.put(id, value) }
    override fun readFrom(json: JSONObject) { value = json.optInt(id, fallback) }
    override fun summary(): String = if (value == 0) "accent" else "#%06X".format(value and 0xFFFFFF)
}

class LenixKeybindSetting(
    id: String,
    label: String,
    description: String = "",
    private val fallback: Int = 0,
) : LenixSetting(id, label, description) {

    /** Código de tecla; 0 = sem atalho. */
    var code: Int = fallback

    override fun isDefault(): Boolean = code == fallback
    override fun reset() { code = fallback }
    override fun writeTo(json: JSONObject) { json.put(id, code) }
    override fun readFrom(json: JSONObject) { code = json.optInt(id, fallback) }
    override fun summary(): String = if (code == 0) "nenhum" else "código $code"
}

class LenixTextSetting(
    id: String,
    label: String,
    description: String = "",
    private val fallback: String = "",
    val maxLength: Int = 32,
) : LenixSetting(id, label, description) {

    var value: String = fallback

    override fun isDefault(): Boolean = value == fallback
    override fun reset() { value = fallback }
    override fun writeTo(json: JSONObject) { json.put(id, value) }
    override fun readFrom(json: JSONObject) { value = json.optString(id, fallback).take(maxLength) }
    override fun summary(): String = value.ifBlank { "vazio" }
}

/** Todos os settings de um módulo, com leitura e escrita num JSON só. */
class LenixSettingGroup(val moduleId: String, val items: List<LenixSetting>) {

    operator fun get(settingId: String): LenixSetting? = items.firstOrNull { it.id == settingId }

    fun isDefault(): Boolean = items.all { it.isDefault() }

    fun reset() = items.forEach { it.reset() }

    fun toJson(): JSONObject = JSONObject().apply {
        items.forEach { it.writeTo(this) }
    }

    fun load(json: JSONObject?) {
        if (json == null) return
        items.forEach { it.readFrom(json) }
    }
}
