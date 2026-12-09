package dev.armbat

/**
 * Fase 3 do port: catálogo dos módulos de HUD do Glide, já descritos com o
 * modelo de settings da Fase 2.
 *
 * Cada entrada é só dado -- quando o renderizador de cada módulo existir, a
 * tela é montada sozinha a partir daqui. As chaves de persistência usam o
 * prefixo do módulo para não colidirem com o `Config` atual.
 */
object LenixHudCatalog {

    val arrayList = LenixSettingGroup(
        "arraylist",
        listOf(
            LenixBoolSetting("arraylist_enabled", "ArrayList", "Lista os módulos ativos"),
            LenixModeSetting(
                "arraylist_side", "Lado", "Onde a lista encosta",
                listOf("Esquerda", "Direita"),
            ),
            LenixNumberSetting("arraylist_scale", "Escala", "", 1f, 0.5f, 3f, 0.05f, "x"),
            LenixBoolSetting("arraylist_rainbow", "Rainbow", "Matiz animado no texto"),
            LenixBoolSetting("arraylist_background", "Fundo", "Caixa atrás das linhas", true),
            LenixNumberSetting("arraylist_spacing", "Espaço", "", 3f, 0f, 16f, 1f, " px"),
        ),
    )

    val armor = LenixSettingGroup(
        "armor",
        listOf(
            LenixBoolSetting("armor_enabled", "ArmorStatus", "Durabilidade das peças"),
            LenixModeSetting(
                "armor_order", "Ordem", "",
                listOf("Capacete → Botas", "Botas → Capacete"),
            ),
            LenixBoolSetting("armor_percent", "Porcentagem", "Mostra % em vez dos pontos"),
            LenixBoolSetting("armor_icons", "Ícones", "Desenha o ícone de cada peça", true),
        ),
    )

    val potion = LenixSettingGroup(
        "potion",
        listOf(
            LenixBoolSetting("potion_enabled", "PotionStatus", "Efeitos ativos"),
            LenixBoolSetting("potion_duration", "Duração", "Tempo restante", true),
            LenixBoolSetting("potion_amplifier", "Nível", "Mostra o amplificador", true),
            LenixModeSetting(
                "potion_style", "Estilo", "",
                listOf("Ícone + texto", "Só ícone", "Só texto"),
            ),
        ),
    )

    val scoreboard = LenixSettingGroup(
        "scoreboard",
        listOf(
            LenixBoolSetting("scoreboard_enabled", "Scoreboard", "Placar do servidor"),
            LenixBoolSetting("scoreboard_numbers", "Números", "Mostra a coluna de score", true),
            LenixNumberSetting("scoreboard_scale", "Escala", "", 1f, 0.5f, 3f, 0.05f, "x"),
            LenixColorSetting("scoreboard_color", "Cor", "0 usa o accent"),
        ),
    )

    val coords = LenixSettingGroup(
        "coords",
        listOf(
            LenixBoolSetting("coords_enabled", "Coords", "Posição do jogador"),
            LenixModeSetting(
                "coords_format", "Formato", "",
                listOf("X Y Z", "X / Y / Z", "XYZ juntos"),
            ),
            LenixBoolSetting("coords_nether", "Converter Nether", "Mostra as duas dimensões", true),
            LenixBoolSetting("coords_biome", "Bioma", "Nome do bioma embaixo"),
        ),
    )

    val groups: List<LenixSettingGroup> = listOf(
        arrayList, armor, potion, scoreboard, coords,
    )

    fun group(id: String): LenixSettingGroup? = groups.firstOrNull { it.moduleId == id }

    /** Carrega os grupos salvos; chave ausente deixa o padrão do catálogo. */
    fun load(prefs: android.content.SharedPreferences) {
        groups.forEach { group ->
            val raw = prefs.getString("catalog_${group.moduleId}", null) ?: return@forEach
            runCatching { group.load(org.json.JSONObject(raw)) }
        }
    }

    /** Grava só o que saiu do padrão, para não inchar as preferências. */
    fun save(prefs: android.content.SharedPreferences) {
        val editor = prefs.edit()
        groups.forEach { group ->
            if (group.isDefault()) {
                editor.remove("catalog_${group.moduleId}")
            } else {
                editor.putString("catalog_${group.moduleId}", group.toJson().toString())
            }
        }
        editor.apply()
    }
}
