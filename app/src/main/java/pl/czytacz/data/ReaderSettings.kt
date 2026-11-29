package pl.czytacz.data

import android.content.Context

enum class ReaderTheme(val label: String, val background: Int, val text: Int, val highlight: Int, val status: Int) {
    DAY("Dzień", 0xFFFFFFFF.toInt(), 0xFF1A1A1A.toInt(), 0x66FFD54F, 0xFF707070.toInt()),
    SEPIA("Sepia", 0xFFF4ECD8.toInt(), 0xFF3B2F2F.toInt(), 0x66E0A040, 0xFF8A7A66.toInt()),
    PAPER("Papier", 0xFFE8E4DA.toInt(), 0xFF202020.toInt(), 0x6680CBC4, 0xFF6F6F6F.toInt()),
    NIGHT("Noc", 0xFF1E1E1E.toInt(), 0xFFB8B8B8.toInt(), 0x664FC3F7, 0xFF7A7A7A.toInt()),
    BLACK("Czarny (AMOLED)", 0xFF000000.toInt(), 0xFF9E9E9E.toInt(), 0x66FF8A65, 0xFF5E5E5E.toInt()),
    GREEN("Zielony", 0xFFCCE8CF.toInt(), 0xFF1E3320.toInt(), 0x66FFB74D, 0xFF4E6B50.toInt()),
}

enum class FontFamily(val label: String, val family: String) {
    SERIF("Szeryfowa", "serif"),
    SANS("Bezszeryfowa", "sans-serif"),
    CONDENSED("Wąska", "sans-serif-condensed"),
    MONO("Stała szerokość", "monospace"),
    SERIF_MONO("Maszynowa", "serif-monospace"),
}

/** What a tap in each of the 9 screen zones does, in the style of AlReader. */
enum class TapAction(val label: String) { PREV("Poprzednia strona"), NEXT("Następna strona"), MENU("Menu"), TTS("Czytaj / pauza"), NONE("Nic") }

data class ReaderSettings(
    val theme: ReaderTheme = ReaderTheme.SEPIA,
    val font: FontFamily = FontFamily.SERIF,
    val fontSizeSp: Float = 20f,
    val lineSpacing: Float = 1.25f,
    val marginDp: Int = 18,
    val paragraphIndentEm: Float = 1.5f,
    val paragraphSpacing: Float = 0.3f,
    val justify: Boolean = true,
    val hyphenate: Boolean = true,
    val bold: Boolean = false,
    val volumeKeysPaging: Boolean = true,
    val keepScreenOn: Boolean = true,
    val showStatusBar: Boolean = true,
    val brightnessGesture: Boolean = true,
    val pageAnimation: Boolean = true,
    /** 3x3 zones, row by row. */
    val tapZones: List<TapAction> = listOf(
        TapAction.PREV, TapAction.PREV, TapAction.NEXT,
        TapAction.PREV, TapAction.MENU, TapAction.NEXT,
        TapAction.PREV, TapAction.NEXT, TapAction.NEXT,
    ),
) {
    companion object {
        private const val PREFS = "reader_settings"

        fun load(context: Context): ReaderSettings {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val d = ReaderSettings()
            return ReaderSettings(
                theme = enumOr(p.getString("theme", null), d.theme),
                font = enumOr(p.getString("font", null), d.font),
                fontSizeSp = p.getFloat("fontSize", d.fontSizeSp),
                lineSpacing = p.getFloat("lineSpacing", d.lineSpacing),
                marginDp = p.getInt("margin", d.marginDp),
                paragraphIndentEm = p.getFloat("indent", d.paragraphIndentEm),
                paragraphSpacing = p.getFloat("paraSpacing", d.paragraphSpacing),
                justify = p.getBoolean("justify", d.justify),
                hyphenate = p.getBoolean("hyphenate", d.hyphenate),
                bold = p.getBoolean("bold", d.bold),
                volumeKeysPaging = p.getBoolean("volumeKeys", d.volumeKeysPaging),
                keepScreenOn = p.getBoolean("keepScreenOn", d.keepScreenOn),
                showStatusBar = p.getBoolean("statusBar", d.showStatusBar),
                brightnessGesture = p.getBoolean("brightnessGesture", d.brightnessGesture),
                pageAnimation = p.getBoolean("pageAnimation", d.pageAnimation),
                tapZones = p.getString("tapZones", null)?.split(',')?.map { enumOr(it, TapAction.NONE) }
                    ?.takeIf { it.size == 9 } ?: d.tapZones,
            )
        }

        private inline fun <reified E : Enum<E>> enumOr(name: String?, default: E): E =
            name?.let { n -> enumValues<E>().firstOrNull { it.name == n } } ?: default
    }

    fun save(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
            putString("theme", theme.name)
            putString("font", font.name)
            putFloat("fontSize", fontSizeSp)
            putFloat("lineSpacing", lineSpacing)
            putInt("margin", marginDp)
            putFloat("indent", paragraphIndentEm)
            putFloat("paraSpacing", paragraphSpacing)
            putBoolean("justify", justify)
            putBoolean("hyphenate", hyphenate)
            putBoolean("bold", bold)
            putBoolean("volumeKeys", volumeKeysPaging)
            putBoolean("keepScreenOn", keepScreenOn)
            putBoolean("statusBar", showStatusBar)
            putBoolean("brightnessGesture", brightnessGesture)
            putBoolean("pageAnimation", pageAnimation)
            putString("tapZones", tapZones.joinToString(",") { it.name })
            apply()
        }
    }
}

