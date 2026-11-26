package big.town.runyn

import org.junit.Assert.assertEquals
import org.junit.Test

class ClusterCommandsTest {
    @Test
    fun startingFromRunynExplicitlyEnablesTheCardEvenAfterADockAssignment() {
        assertEquals(
            "am force-stop  ru.yandex.yandexnavi ; am broadcast -a ru.big.town.anative.CLUSTER_NAVI --es component ru.yandex.yandexnavi/.Main --ei enable 1",
            startCommand("ru.yandex.yandexnavi", "ru.yandex.yandexnavi/.Main")
        )
    }

    @Test
    fun stoppingUsesAnExplicitDisabledState() {
        assertEquals(
            "am force-stop  ru.yandex.yandexnavi ; am broadcast -a ru.big.town.anative.CLUSTER_NAVI --ei enable 0",
            stopCommand("ru.yandex.yandexnavi")
        )
    }
}
