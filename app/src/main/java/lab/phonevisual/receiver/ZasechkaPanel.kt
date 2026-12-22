// SPDX-License-Identifier: GPL-2.0-only
package lab.phonevisual.receiver

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.TextUtils
import android.text.method.DigitsKeyListener
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout

internal class ZasechkaPanel(context: Context, private val race: Zasechka, showPicture: () -> Unit) : LinearLayout(context) {
    private val connection = PillButton(context, "Подключить")
    private val start = PillButton(context, "Старт гонки", primary = true)
    private val stop = PillButton(context, "Стоп гонки")
    private val pilot = PillButton(context, "Выбрать пилота").apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val pilotChoices = LinearLayout(context).apply { orientation = VERTICAL; visibility = GONE }
    private val count = Segmented(context, List(10) { (it + 1).toString() }, race.count - 1) {
        race.changeCount(it + 1)
    }.apply { label = "Кругов подряд" }
    private val countLabel = label(context, "Кругов подряд", 13f, Skin.TEXT_2)
    private val manual = PillButton(context, "Записать DVR")
    private val status = label(context, "", 13f, Skin.TEXT_2)
    private val raceState = label(context, "", 15f, Skin.ACCENT, medium = true)
    private val command = label(context, "", 13f, Skin.TEXT_2)
    private val report = label(context, "", 13f, Skin.TEXT_2)
    private val open = PillButton(context, "Открыть файл DVR")
    private val auto = Toggle(context, race.armed) { race.setArmed(it) }
    private val sound = Toggle(context, race.soundEnabled) { race.setSound(it) }
    private val formats = listOf("Больше кругов за время", "Лучший круг за N кругов",
        "Сумма времени N кругов", "Лучший круг за время")
    private val modes = LinearLayout(context).apply { orientation = VERTICAL; visibility = GONE }
    private val format = PillButton(context, formats.first())
    private val time = editor("90", "0123456789:")
    private val timeLabel = label(context, "Время гонки · М:СС или секунды", 13f, Skin.TEXT_2)
    private val targetLaps = editor("3", "0123456789")
    private val targetLabel = label(context, "Кругов до финиша", 13f, Skin.TEXT_2)
    private val saveSettings = PillButton(context, "Сохранить на C3")
    private val settingsNotice = label(context, "", 13f, Skin.WARN)
    private var selectedFormat = 1
    private var shownSettings: RaceSettings? = null
    private val reportCard = card("Отчёт DVR")
    val controls: View = LinearLayout(context).apply {
        orientation = VERTICAL
        setPadding(dpi(12f), dpi(10f), dpi(12f), 0)
        addView(row(start, stop))
        addView(divider(context), LayoutParams(-1, dpi(1f)).apply { topMargin = dpi(8f) })
    }

    init {
        orientation = VERTICAL
        val raceCard = card("Управление гонкой")
        raceCard.addView(status)
        raceCard.addView(raceState, spaced())
        raceCard.addView(command, spaced())
        raceCard.addView(pilot, spaced())
        raceCard.addView(pilotChoices)
        raceCard.addView(row(connection, PillButton(context, "Картинка").apply {
            setOnClickListener { showPicture() }
        }), spaced())
        raceCard.addView(PillButton(context, "Пилоты и калибровка").apply {
            setOnClickListener { launch(Intent(Intent.ACTION_VIEW, Uri.parse("http://192.168.4.1/#calibration"))) }
        }, spaced())
        addView(raceCard)

        val settings = card("Настройки гонки")
        settings.addView(format, spaced())
        settings.addView(modes)
        settings.addView(timeLabel, spaced())
        settings.addView(time, spaced())
        settings.addView(targetLabel, spaced())
        settings.addView(targetLaps, spaced())
        settings.addView(saveSettings, spaced())
        settings.addView(settingsNotice, spaced())
        settings.addView(SettingRow(context, "Звуки гонки", "Отсчёт, старт и финиш", sound))
        addView(settings, spaced())

        val dvrCard = card("DVR")
        dvrCard.addView(SettingRow(context, "Лучший результат", "Запись со старта · сохранение после финиша", auto))
        dvrCard.addView(countLabel)
        dvrCard.addView(count, LayoutParams(-1, dpi(42f)).apply { topMargin = dpi(4f) })
        dvrCard.addView(manual, spaced())
        addView(dvrCard, spaced())

        reportCard.addView(report)
        reportCard.addView(open, spaced())
        addView(reportCard, spaced())

        connection.setOnClickListener { race.connect() }
        start.setOnClickListener { race.raceCommand(true) }
        stop.setOnClickListener { race.raceCommand(false) }
        format.setOnClickListener {
            if (modes.visibility == VISIBLE) closeModes()
            else {
                formats.forEachIndexed { index, name ->
                    modes.addView(PillButton(context, name, primary = index + 1 == selectedFormat).apply {
                        setOnClickListener {
                            selectedFormat = index + 1
                            closeModes()
                            showFormat()
                        }
                    }, spaced())
                }
                modes.visibility = VISIBLE
            }
        }
        saveSettings.setOnClickListener {
            val seconds = durationSeconds(time.text.toString())
            val laps = targetLaps.text.toString().toIntOrNull() ?: 0
            if (seconds == null || selectedFormat in 2..3 && laps !in 1..128) {
                settingsNotice.text = "Введите время от 1 секунды до 60 минут и число кругов от 1 до 128."
                settingsNotice.visibility = VISIBLE
            } else {
                settingsNotice.visibility = GONE
                race.changeRaceSettings(selectedFormat, seconds * 1000, laps)
            }
        }
        settingsNotice.visibility = GONE
        pilot.setOnClickListener {
            if (pilotChoices.visibility == VISIBLE) closePilotChoices()
            else {
                race.pilots.forEach { option ->
                    pilotChoices.addView(PillButton(context, "${option.label} · ${option.freq} МГц",
                        primary = option.slot == race.slot).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        setOnClickListener {
                            closePilotChoices()
                            race.select(option.slot)
                        }
                    }, spaced())
                }
                pilotChoices.visibility = VISIBLE
            }
        }
        manual.setOnClickListener { race.toggleManual() }
        open.setOnClickListener {
            race.savedFile?.let {
                launch(Intent(Intent.ACTION_VIEW).setDataAndType(it, "video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            }
        }
        render()
    }

    private fun card(title: String) = LinearLayout(context).apply {
        orientation = VERTICAL
        background = rounded(Skin.SURFACE, dp(8f), Skin.STROKE, dpi(1f))
        setPadding(dpi(10f), dpi(6f), dpi(10f), dpi(8f))
        addView(label(context, title, 16f, Skin.TEXT, medium = true), LayoutParams(-1, dpi(32f)))
    }

    private fun spaced() = LayoutParams(-1, -2).apply { topMargin = dpi(8f) }

    private fun editor(example: String, digits: String) = EditText(context).apply {
        hint = example
        isSingleLine = true
        keyListener = DigitsKeyListener.getInstance(digits)
        setTextColor(Skin.TEXT)
        setHintTextColor(Skin.TEXT_3)
        background = rounded(Skin.FILL, dp(7f), Skin.STROKE, dpi(1f))
        setPadding(dpi(10f), dpi(6f), dpi(10f), dpi(6f))
    }

    private fun durationSeconds(text: String): Int? {
        val parts = text.trim().split(':')
        return when (parts.size) {
            1 -> parts[0].toIntOrNull()
            2 -> {
                val minutes = parts[0].toIntOrNull()?.takeIf { it in 0..60 } ?: return null
                val seconds = parts[1].toIntOrNull()?.takeIf { it in 0..59 } ?: return null
                minutes * 60 + seconds
            }
            else -> null
        }?.takeIf { it in 1..3600 }
    }

    private fun closeModes() {
        modes.visibility = GONE
        modes.removeAllViews()
    }

    private fun showFormat() {
        format.text = formats[selectedFormat - 1]
        val counted = selectedFormat in 2..3
        timeLabel.text = if (counted) "Лимит времени · М:СС или секунды" else "Время гонки · М:СС или секунды"
        targetLabel.visibility = if (counted) VISIBLE else GONE
        targetLaps.visibility = targetLabel.visibility
    }

    private fun closePilotChoices() {
        pilotChoices.visibility = GONE
        pilotChoices.removeAllViews()
    }

    private fun row(first: View, second: View) = LinearLayout(context).apply {
        addView(first, LayoutParams(0, -2, 1f).apply { marginEnd = dpi(8f) })
        addView(second, LayoutParams(0, -2, 1f))
    }

    private fun launch(intent: Intent) {
        runCatching { context.startActivity(intent) }
            .onFailure { status.text = "Нет приложения для открытия." }
    }

    fun render() {
        status.text = race.status
        raceState.text = race.raceStatus
        raceState.visibility = if (race.raceStatus.isBlank()) GONE else VISIBLE
        command.text = race.commandMessage
        command.visibility = if (race.commandMessage.isBlank()) GONE else VISIBLE
        start.isEnabled = race.canStart
        stop.isEnabled = race.canStop
        val settings = race.raceSettings
        if (settings != shownSettings) {
            shownSettings = settings
            selectedFormat = settings?.format ?: 1
            val seconds = settings?.durationMs?.div(1000)
            time.setText(seconds?.let { "${it / 60}:${(it % 60).toString().padStart(2, '0')}" }.orEmpty())
            targetLaps.setText((settings?.laps?.takeIf { it > 0 } ?: 3).toString())
        }
        showFormat()
        format.isEnabled = race.canConfigure
        time.isEnabled = race.canConfigure
        targetLaps.isEnabled = race.canConfigure
        saveSettings.isEnabled = race.canConfigure
        if (!race.canConfigure && modes.visibility == VISIBLE) closeModes()
        sound.set(race.soundEnabled)
        connection.text = if (race.connected) "Отключить" else "Подключить"
        pilot.text = race.pilots.firstOrNull { it.slot == race.slot }?.let { "${it.label} · ${it.freq} МГц" } ?: "Выбрать пилота"
        pilot.isEnabled = race.pilots.isNotEmpty()
        if (!pilot.isEnabled && pilotChoices.visibility == VISIBLE) closePilotChoices()
        auto.set(race.armed)
        count.visibility = if (race.seriesAllowed) VISIBLE else GONE
        countLabel.visibility = count.visibility
        count.select(race.count - 1)
        manual.text = if (race.manual) "Сохранить DVR" else "Записать DVR"
        manual.isEnabled = race.pilots.isNotEmpty()
        report.text = race.report
        reportCard.visibility = if (race.report.isNotBlank()) VISIBLE else GONE
        open.visibility = if (race.savedFile != null) VISIBLE else GONE
    }
}
