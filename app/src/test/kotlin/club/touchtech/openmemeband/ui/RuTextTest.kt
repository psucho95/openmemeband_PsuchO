package club.touchtech.openmemeband.ui

import club.touchtech.openmemeband.health.SportCodes
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class RuTextTest {
    private val cyrillic = Regex("[а-яёА-ЯЁ]")

    @Test
    fun `every sport has a Russian name`() {
        for (code in 1..10_100) {
            val name = SportCodes.byCode(code)?.name ?: continue
            if (name == "Just Dance" || name == "BMX") continue
            assertTrue(cyrillic.containsMatchIn(RuText.translate(name)), name)
        }
        assertNotNull(SportCodes.byCode(1))
    }

    @Test
    fun `results with values in them`() {
        assertEquals("Экспортировано: шаги: 5, SpO2: 3, активные ккал: 2", RuText.translate("Exported 5 steps, 3 SpO2, 2 active kcal"))
        assertEquals("Импортировано: минуты: 9, сон: 2 (с оценкой: 1)", RuText.translate("Imported 9 minutes, 2 sleeps (1 with scores)"))
        assertEquals("Импортировано: сон: 2 (тренировок уже было: 4)", RuText.translate("Imported 2 sleeps (4 workouts were already here)"))
        assertEquals("Отправка прервалась: связь пропала", RuText.translate("Sending stopped: the link went down"))
        assertEquals("Не вышло: IOException", RuText.translate("Failed: IOException"))
        assertEquals("Прервалось: Экспортировано: шаги: 1 (IOException)", RuText.translate("Failed after Exported 1 steps: IOException"))
    }

    @Test
    fun `leaves alone what it doesn't know`() {
        assertEquals("My own face", RuText.translate("My own face"))
    }
}
