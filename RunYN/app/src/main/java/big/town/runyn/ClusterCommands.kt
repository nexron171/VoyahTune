package big.town.runyn

fun stopCommand(packageName: String) =
    "am force-stop  $packageName ; am broadcast -a ru.big.town.anative.CLUSTER_NAVI --ei enable 0"

/** An explicit start must not toggle off a card already opened from a dock assignment. */
fun startCommand(packageName: String, component: String) =
    "am force-stop  $packageName ; am broadcast -a ru.big.town.anative.CLUSTER_NAVI --es component $component --ei enable 1"
