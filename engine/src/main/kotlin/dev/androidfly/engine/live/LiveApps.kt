package dev.androidfly.engine.live

import dev.androidfly.engine.AppInfo
import dev.androidfly.engine.Screen
import dev.androidfly.engine.appAliasesFor
import dev.androidfly.engine.key
import dev.androidfly.engine.restricted

private const val MAX_APP_LABEL_LENGTH = 100

private fun validAppLabel(label: String) = label.isNotBlank() && label.length <= MAX_APP_LABEL_LENGTH &&
    label.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() } && label.key().isNotBlank()

/** One local catalog for both the app picker and the provider's temporary choice IDs. */
fun availableLiveApps(launchable: List<AppInfo>): List<AppInfo> = launchable.asSequence()
    .filter { it.packageName != "dev.androidfly" && !Screen(it.packageName, emptyList()).restricted() }
    .filter { it.name != it.packageName && validAppLabel(it.name) }
    .distinctBy { it.packageName }
    .toList()

/** Search installed app labels, packages and aliases in the manual app picker. */
fun matchesLiveAppSearch(app: AppInfo, query: String): Boolean {
    val term = query.key()
    return term.isEmpty() || term in app.name.key() || term in app.packageName.key() ||
        appAliasesFor(app).any { term in it }
}
