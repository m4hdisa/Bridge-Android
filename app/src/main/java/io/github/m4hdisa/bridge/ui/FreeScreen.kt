package io.github.m4hdisa.bridge.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.m4hdisa.bridge.AppModel
import io.github.m4hdisa.bridge.Fox
import io.github.m4hdisa.bridge.R
import io.github.m4hdisa.bridge.Warp
import io.github.m4hdisa.bridge.WayKind
import io.github.m4hdisa.bridge.Ways
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** How many of the free configs show before "Show all". */
private const val FREE_CONFIGS_SHOWN = 5

/**
 * The Free page: every free way as a tile (Auto connection and the advanced connection first, the
 * full test last), each opening its box in a sheet, then the free public configs Bridge collects.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FreePage(model: AppModel, onPublic: () -> Unit, onPicked: () -> Unit) {
    val scope = rememberCoroutineScope()
    // The way whose sheet is open: "warp", "fox", "auto", "chain", "test", a network's id, or none.
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    var signingIn by remember { mutableStateOf(false) }
    var pick by remember { mutableStateOf<WayPick?>(null) }
    var sheet by remember { mutableStateOf<Sheet?>(null) }
    var showAll by rememberSaveable { mutableStateOf(false) }
    // A tile's tap puts its way in use; its ⋯ key opens its box. With nothing to use yet (the full
    // test, Firefox VPN or Proton VPN before signing in), the tap opens the box too.
    fun tap(key: String, id: String?, canUse: Boolean = true) {
        if (id == null || !canUse) open = key
        else if (model.selected != id) model.pickWay(id)
    }
    fun pickConfig(id: String) {
        model.select(id)
        // A moment to see the tick, then back to the connect key.
        scope.launch {
            delay(220)
            onPicked()
        }
    }
    val kinds = Ways.FREE.filter { it in model.ways }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        AppHeader(stringResource(R.string.nav_free), { HeaderTile(Icons.GiftFill) }) {
            if (kinds.isNotEmpty()) HeaderAction(Icons.Gauge, stringResource(R.string.test_title), { open = "test" })
        }
        Spacer(Modifier.height(10.dp))
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(bottom = 12.dp)) {
            item(key = "ways") {
                FreeTiles(model, kinds, { open = it }) { key ->
                    when (key) {
                        "warp" -> tap(key, Warp.ID)
                        // Signed in, a tap puts Firefox VPN in use; before that it opens its box.
                        "fox" -> tap(key, Fox.ID, model.foxAccounts?.any { it.ready } == true)
                        "auto" -> tap(key, Ways.AUTO_FREE)
                        "chain" -> tap(key, Ways.CHAIN)
                        "test" -> tap(key, null)
                        else -> WayKind.of(key)?.let { tap(key, Ways.idOf(it), usable(model, it)) }
                    }
                }
            }
            // The free configs from public channels: the public subscription, with its fastest few.
            val public = model.subscriptions.firstOrNull { it.public }
            val list = public?.let { p -> model.servers.filter { it.subscription == p.id } }.orEmpty()
            item(key = "configs-head") {
                Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(top = 8.dp, start = 4.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.free_configs), style = MaterialTheme.typography.labelLarge, color = Bridge.mutedForeground, modifier = Modifier.weight(1f))
                    if (list.isNotEmpty()) Text(list.size.toString(), style = MaterialTheme.typography.bodySmall)
                }
            }
            if (public == null) {
                item(key = "configs-get") {
                    BridgeCard(padding = PaddingValues(14.dp)) {
                        Text(stringResource(R.string.menu_public_hint), style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.height(10.dp))
                        FillButton(stringResource(R.string.menu_public_short), Icons.Sparkles, onPublic, Modifier.fillMaxWidth())
                    }
                }
            } else {
                item(key = "configs-panel") {
                    SourcePanel(model, public, list) { sheet = Sheet.Source(public, list) }
                    Spacer(Modifier.height(8.dp))
                }
                val good = fastestFirst(list.filter { model.parse(it).isSuccess })
                if (public.id in model.updating) {
                    items(good.size.coerceIn(3, FREE_CONFIGS_SHOWN)) { LoadingRow() }
                } else {
                    items(if (showAll) good else good.take(FREE_CONFIGS_SHOWN), key = { it.id }) { s ->
                        ServerRow(model, s, null, { pickConfig(s.id) }, { sheet = Sheet.Config(s) })
                    }
                    if (!showAll && good.size > FREE_CONFIGS_SHOWN) {
                        item(key = "configs-all") { FoldKey(stringResource(R.string.show_all, good.size), false) { showAll = true } }
                    }
                }
            }
        }
    }

    open?.let { key ->
        ModalBottomSheet(onDismissRequest = { open = null }, containerColor = Bridge.popover) {
            CompositionLocalProvider(LocalInSheet provides true) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
                    WaySheetHead(model, key)
                    when (key) {
                        "warp" -> if (model.warpAvailable) {
                            WarpLocations(model)
                            WarpAdvanced(model) { pick = it }
                        }
                        "fox" -> if (model.foxAvailable) FoxBox(model) { signingIn = true }
                        "auto" -> AutoFreeBox(model)
                        "chain" -> ChainDetails(model) { pick = it }
                        "test" -> TestBox(model) {
                            open = null
                            onPicked()
                        }
                        else -> WayKind.of(key)?.let { kind -> WayDetails(model, kind) { pick = it } }
                    }
                }
            }
        }
    }
    WaySheet(model, pick) { pick = it }
    if (signingIn) {
        // While a sign-in is going, a swipe or a tap outside doesn't hide the sheet (only Cancel or back
        // does); if it goes anyway, FoxSignInSheet cancels the sign-in as it leaves.
        var foxBusy by remember { mutableStateOf(false) }
        // Opened all the way, so the buttons show above the keyboard at once.
        val foxSheet = rememberModalBottomSheetState(skipPartiallyExpanded = true, confirmValueChange = { it != SheetValue.Hidden || !foxBusy })
        ModalBottomSheet(onDismissRequest = { signingIn = false }, sheetState = foxSheet, containerColor = Bridge.popover) {
            FoxSignInSheet(model, onBusy = { foxBusy = it }) { signingIn = false }
        }
    }
    ConfigsSheets(model, sheet) { sheet = it }
}

/** Whether the way behind a tile's key is the one in use; the full test never is. */
private fun inUse(model: AppModel, key: String): Boolean = when (key) {
    "warp" -> model.warpSelected
    "fox" -> model.foxSelected
    "auto" -> model.selected == Ways.AUTO_FREE
    "chain" -> model.selected == Ways.CHAIN
    "test" -> false
    else -> WayKind.of(key)?.let { model.selected == Ways.idOf(it) } == true
}

/** The top of a way's sheet: its mark and name, and "In use" in green when it is the one in use. */
@Composable
private fun WaySheetHead(model: AppModel, key: String) {
    val kind = WayKind.of(key)
    Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(30.dp), contentAlignment = Alignment.Center) { TileMark(model, key, Bridge.popover) }
        Spacer(Modifier.width(10.dp))
        val title = when (key) {
            "warp" -> stringResource(R.string.warp_name)
            "fox" -> stringResource(R.string.fox_name)
            "auto" -> stringResource(R.string.auto_free_name)
            "chain" -> stringResource(R.string.chain_title)
            "test" -> stringResource(R.string.test_title)
            else -> kind?.label.orEmpty()
        }
        Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (inUse(model, key)) Text(stringResource(R.string.in_use), style = MaterialTheme.typography.labelLarge, color = Bridge.success)
    }
}

/** A way's mark, on its tile and at the top of its sheet. */
@Composable
private fun TileMark(model: AppModel, key: String, ground: androidx.compose.ui.graphics.Color) {
    when (key) {
        "warp" -> WarpMark(warpShownCode(model), ground)
        "fox" -> FoxMark()
        "auto" -> Icon(Icons.Sparkles, null, Modifier.size(22.dp), tint = Bridge.brand)
        "chain" -> Icon(Icons.Waypoints, null, Modifier.size(22.dp), tint = Bridge.brand)
        "test" -> Icon(Icons.Gauge, null, Modifier.size(22.dp), tint = Bridge.brand)
        else -> WayKind.of(key)?.let { WayMark(it, 24.dp) }
    }
}

/**
 * The free ways as tiles: Auto connection and the advanced connection each across the page, then
 * Free WARP, Firefox VPN and each network two to a row, and the full test across the page.
 */
@Composable
private fun FreeTiles(model: AppModel, kinds: List<WayKind>, onMore: (String) -> Unit, onTap: (String) -> Unit) {
    @Composable
    fun tile(key: String, modifier: Modifier) {
        val on = inUse(model, key)
        val kind = WayKind.of(key)
        val title = when (key) {
            "warp" -> stringResource(R.string.warp_name)
            "fox" -> stringResource(R.string.fox_name)
            "auto" -> stringResource(R.string.auto_free_name)
            "chain" -> stringResource(R.string.chain_title)
            "test" -> stringResource(R.string.test_title)
            else -> kind?.label.orEmpty()
        }
        val line = when (key) {
            "warp" -> warpLocationName(model.warpLocation)
            "fox" -> foxLine(model)
            "auto" -> autoFreeLine(model)
            "chain" -> chainName(model.chain)
            "test" -> testLine(model)
            else -> kind?.let { wayTileLine(model, it) }.orEmpty()
        }
        val ground = if (key == "warp" && on) TileOn.compositeOver(Bridge.card) else Bridge.card
        // The full test has nothing to put in use: its tap opens it, so it needs no ⋯ key.
        SmartTile(on, { TileMark(model, key, ground) }, title, line, { onTap(key) }, false, modifier, if (key == "test") null else ({ onMore(key) }))
    }
    val paired = buildList {
        if (model.warpAvailable) add("warp")
        if (model.foxAvailable) add("fox")
        addAll(kinds.map { it.id })
    }
    Column(Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (kinds.isNotEmpty()) {
            tile("auto", Modifier.fillMaxWidth())
            tile("chain", Modifier.fillMaxWidth())
        }
        for (row in paired.chunked(2)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { tile(it, Modifier.weight(1f)) }
                if (row.size == 1) Spacer(Modifier.weight(1f))
            }
        }
        if (kinds.isNotEmpty()) tile("test", Modifier.fillMaxWidth())
    }
}
