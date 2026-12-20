package io.github.m4hdisa.bridge.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.text.format.DateUtils
import android.text.format.Formatter
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.m4hdisa.bridge.AUTO
import io.github.m4hdisa.bridge.AppModel
import io.github.m4hdisa.bridge.Fox
import io.github.m4hdisa.bridge.OwnRelay
import io.github.m4hdisa.bridge.Store
import io.github.m4hdisa.bridge.WayKind
import io.github.m4hdisa.bridge.R
import io.github.m4hdisa.bridge.Pings
import io.github.m4hdisa.bridge.Server
import io.github.m4hdisa.bridge.Subscription
import io.github.m4hdisa.bridge.Warp
import io.github.m4hdisa.bridge.Ways
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val TAB_ALL = "all"
private const val TAB_MANUAL = "manual"

/** What a bottom sheet about configs is about; the Servers and Free pages both open them. */
internal sealed interface Sheet {
    data class Config(val server: Server) : Sheet
    data class Source(val subscription: Subscription?, val servers: List<Server>) : Sheet
}

/**
 * The Servers page: the user's own configs only (the free ways and the public list are on the Free
 * page). Auto and what the configs go through on top, then one source at a time behind tabs that
 * stay in view, its usage in one card and its servers fastest first. Choosing one goes back to the
 * dashboard; everything else about a server or a source is in a sheet behind "more".
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
fun ServersPage(model: AppModel, onAdd: () -> Unit, onPublic: () -> Unit, onPicked: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val subscriptions = model.subscriptions.filter { !it.public }
    val publicIds = model.subscriptions.filter { it.public }.map { it.id }.toSet()
    // Lowest ping first in every list, then the untested, then the ones that failed (as on Windows).
    val servers = remember(model.servers, publicIds) { Pings.byPing(model.servers.filter { it.subscription !in publicIds }) { it.delay } }
    val manual = servers.filter { s -> s.subscription == null || subscriptions.none { it.id == s.subscription } }
    fun inTab(id: String) = when (id) {
        TAB_ALL -> servers
        TAB_MANUAL -> manual
        else -> servers.filter { it.subscription == id }
    }
    var tab by remember {
        val chosen = servers.firstOrNull { it.id == model.selected }
        mutableStateOf(chosen?.let { s -> if (subscriptions.any { it.id == s.subscription }) s.subscription else TAB_MANUAL } ?: TAB_ALL)
    }
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var sheet by remember { mutableStateOf<Sheet?>(null) }
    var showUnusable by remember(tab) { mutableStateOf(false) }
    var throughOpen by remember { mutableStateOf(false) }
    val tabs = buildList {
        add(TAB_ALL)
        addAll(subscriptions.filter { s -> servers.any { it.subscription == s.id } || s.id in model.updating }.map { it.id })
        if (manual.isNotEmpty()) add(TAB_MANUAL)
    }
    if (tab !in tabs) tab = TAB_ALL
    val subscription = subscriptions.firstOrNull { it.id == tab }
    fun pick(id: String) {
        model.select(id)
        // A moment to see the tick, then back to the connect key.
        scope.launch {
            delay(220)
            onPicked()
        }
    }
    fun label(id: String): String? = when (id) {
        TAB_ALL, TAB_MANUAL -> null
        else -> subscriptions.firstOrNull { it.id == id }?.name
    }
    fun sourceName(s: Server): String = sourceOf(context, model, s)

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        if (searching) {
            Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
                SearchField(query, { query = it }, stringResource(R.string.search_configs), Modifier.weight(1f), focus = true)
                HeaderAction(Icons.X, stringResource(R.string.close), {
                    searching = false
                    query = ""
                })
            }
        } else {
            AppHeader(stringResource(R.string.nav_servers), { HeaderTile(Icons.GlobeHemisphereWestFill) }) {
                HeaderAction(Icons.Search, stringResource(R.string.search_configs), { searching = true }, enabled = servers.isNotEmpty())
                HeaderAction(Icons.Zap, stringResource(R.string.test_all), { model.measure(servers) }, enabled = servers.isNotEmpty())
                HeaderAction(Icons.Plus, stringResource(R.string.add_servers), onAdd)
            }
        }
        Spacer(Modifier.height(10.dp))
        val usable = servers.filter { model.parse(it).isSuccess }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(bottom = 12.dp)) {
            if (searching) {
                val needle = query.trim().lowercase()
                val hits = usable.filter { s -> needle.isEmpty() || "${s.name} ${s.country.orEmpty()} ${model.parse(s).getOrNull()?.kind.orEmpty()}".lowercase().contains(needle) }
                if (hits.isEmpty()) {
                    item { NothingFound(stringResource(R.string.no_configs_match), stringResource(R.string.no_configs_match_hint)) }
                } else {
                    items(fastestFirst(hits), key = { it.id }) { s ->
                        ServerRow(model, s, sourceName(s), { pick(s.id) }, { sheet = Sheet.Config(s) })
                    }
                }
                return@LazyColumn
            }
            if (servers.isEmpty() && subscriptions.isEmpty()) {
                item(key = "empty") { EmptyServers(model, onAdd, onPublic) }
                return@LazyColumn
            }
            item(key = "configs-top") {
                Column(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (usable.size > 1) {
                        SmartTile(model.autoSelected, { Icon(Icons.Zap, null, Modifier.size(20.dp), tint = Bridge.brand) }, stringResource(R.string.auto_name), stringResource(R.string.auto_tile, usable.size), { pick(AUTO) }, false, Modifier.fillMaxWidth())
                    }
                    ThroughRow(model) { throughOpen = true }
                }
            }
            stickyHeader(key = "tabs") {
                Row(Modifier.fillMaxWidth().background(Bridge.background).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (id in tabs) {
                        val name = when (id) {
                            TAB_ALL -> stringResource(R.string.filter_all)
                            TAB_MANUAL -> stringResource(R.string.manual_short)
                            else -> label(id).orEmpty()
                        }
                        ChipTab(name, inTab(id).count { model.parse(it).isSuccess }, tab == id, { tab = id })
                    }
                }
            }
            if (tab != TAB_ALL) {
                item(key = "panel") {
                    SourcePanel(model, subscription, inTab(tab)) { sheet = Sheet.Source(subscription, inTab(tab)) }
                    Spacer(Modifier.height(8.dp))
                }
            }
            val here = inTab(tab)
            val good = here.filter { model.parse(it).isSuccess }
            if (subscription != null && subscription.id in model.updating) {
                items(good.size.coerceAtLeast(3)) { LoadingRow() }
            } else {
                items(fastestFirst(good), key = { it.id }) { s ->
                    ServerRow(model, s, if (tab == TAB_ALL) sourceName(s) else null, { pick(s.id) }, { sheet = Sheet.Config(s) })
                }
            }
            val bad = here.filter { model.parse(it).isFailure }
            if (bad.isNotEmpty()) {
                item(key = "unusable") {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(ItemShape).clickable { showUnusable = !showUnusable }.padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.ChevronDown, null, Modifier.size(16.dp), tint = Bridge.mutedForeground)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.unsupported_count, bad.size), style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (showUnusable) {
                    items(bad, key = { it.id }) { s ->
                        Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp)) {
                            Text(s.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(stringResource(R.string.unusable, model.parse(s).exceptionOrNull()?.message ?: ""), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }

    if (throughOpen) {
        ModalBottomSheet(onDismissRequest = { throughOpen = false }, containerColor = Bridge.popover) {
            ThroughSheet(model) { throughOpen = false }
        }
    }
    ConfigsSheets(model, sheet) { sheet = it }
}

/** Where a config comes from, as its row and sheet say it. */
internal fun sourceOf(context: Context, model: AppModel, s: Server): String =
    model.subscriptions.firstOrNull { it.id == s.subscription }?.let { if (it.public) context.getString(R.string.public_short) else it.name } ?: context.getString(R.string.manual_short)

/** The sheets behind a config's or a source's "more", and a config's QR code. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConfigsSheets(model: AppModel, sheet: Sheet?, onSheet: (Sheet?) -> Unit) {
    val context = LocalContext.current
    var qr by remember { mutableStateOf<Server?>(null) }
    qr?.let { server -> QrDialog(server.link, server.name) { qr = null } }
    when (sheet) {
        is Sheet.Config -> ModalBottomSheet(onDismissRequest = { onSheet(null) }, containerColor = Bridge.popover) {
            ConfigSheet(model, sheet.server, sourceOf(context, model, sheet.server), onQr = {
                onSheet(null)
                qr = sheet.server
            }, onDone = { onSheet(null) })
        }
        is Sheet.Source -> ModalBottomSheet(onDismissRequest = { onSheet(null) }, containerColor = Bridge.popover) {
            SourceSheet(model, sheet.subscription, sheet.servers) { onSheet(null) }
        }
        null -> Unit
    }
}

/** Measured ones first, quickest on top; then those not measured; then those that didn't answer. */
internal fun fastestFirst(servers: List<Server>): List<Server> = servers.sortedBy { s ->
    val delay = s.delay
    when {
        delay == null -> Int.MAX_VALUE - 1
        delay <= 0 -> Int.MAX_VALUE
        else -> delay
    }
}

/** The free ways the user's own configs can go through: none, Auto, or one of them that is ready. */
private fun throughChoices(model: AppModel): List<String?> = buildList {
    add(null)
    add(Ways.AUTO_FREE)
    if (model.warpAvailable) add(Warp.ID)
    if (model.foxAvailable && model.foxAccounts?.any { it.ready } == true) add(Fox.ID)
    for (kind in Ways.FREE) if (kind in model.ways && usable(model, kind)) add(Ways.idOf(kind))
}

/** A relay's mark: straight, Auto, a free way, or one of the user's configs (its flag). */
@Composable
private fun throughMark(id: String?, model: AppModel? = null) {
    val kind = id?.let { Ways.kindOf(it) }
    val server = id?.let { i -> model?.servers?.firstOrNull { it.id == i } }
    when {
        id == null -> DirectionalIcon(Icons.ArrowRight, null, Modifier.size(18.dp))
        server != null -> server.country?.let { RoundFlag(it, 20.dp) } ?: Icon(Icons.Server, null, Modifier.size(18.dp), tint = Bridge.brand)
        kind != null -> WayMark(kind, 20.dp)
        else -> Icon(Icons.Sparkles, null, Modifier.size(18.dp), tint = Bridge.brand)
    }
}

@Composable
private fun throughName(id: String?, model: AppModel? = null): String {
    val server = id?.let { i -> model?.servers?.firstOrNull { it.id == i } }
    return when {
        id == null -> stringResource(R.string.through_none)
        server != null -> displayName(server)
        id == Ways.AUTO_FREE -> stringResource(R.string.auto_free_name)
        else -> Ways.kindOf(id)?.label.orEmpty()
    }
}

/** What the user's own configs go through: straight, or inside one of the free ways (the config's server then sees that way's address). */
@Composable
private fun ThroughRow(model: AppModel, onClick: () -> Unit) {
    ChoiceRow(stringResource(R.string.through_label), { throughMark(model.through) }, if (model.through == null) stringResource(R.string.through_straight) else throughName(model.through), onClick)
}

@Composable
private fun ThroughSheet(model: AppModel, onDone: () -> Unit) {
    Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
        Text(stringResource(R.string.through_title), style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(bottom = 4.dp))
        Text(stringResource(R.string.through_hint), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(bottom = 8.dp))
        for (id in throughChoices(model)) {
            val on = model.through == id
            Row(
                Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(ItemShape).background(if (on) TileOn else Color.Transparent).clickable {
                    model.changeThrough(id)
                    onDone()
                }.padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.width(28.dp), contentAlignment = Alignment.Center) { throughMark(id) }
                Spacer(Modifier.width(12.dp))
                Text(throughName(id), style = MaterialTheme.typography.titleSmall, color = if (on) Bridge.brand else Bridge.foreground, modifier = Modifier.weight(1f))
                if (on) Icon(Icons.Check, null, Modifier.size(18.dp), tint = Bridge.brand)
            }
        }
    }
}

/** What this config really goes through: its own relay, or what all configs go through (null is straight). */
private fun relayOf(model: AppModel, server: Server): String? = when (val own = model.serverRelays[server.id]) {
    null -> model.through
    Store.STRAIGHT -> null
    else -> own.takeIf { o -> o == Ways.AUTO_FREE || Ways.kindOf(o) != null || model.servers.any { it.id == o && it.id != server.id } } ?: model.through
}

/** One config's own relay: like the others, straight, a free way, or another of the user's configs. */
@Composable
private fun ConfigRelaySheet(model: AppModel, server: Server, onDone: () -> Unit) {
    val own = model.serverRelays[server.id]
    val others = model.servers.filter { it.id != server.id && OwnRelay.usable(it) }
    @Composable
    fun row(choice: String?, mark: @Composable () -> Unit, title: String, line: String?) {
        val on = own == choice
        Row(
            Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(ItemShape).background(if (on) TileOn else Color.Transparent).clickable {
                model.changeServerRelay(server.id, choice)
                onDone()
            }.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.width(28.dp), contentAlignment = Alignment.Center) { mark() }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall, color = if (on) Bridge.brand else Bridge.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (!line.isNullOrEmpty()) Text(line, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (on) Icon(Icons.Check, null, Modifier.size(18.dp), tint = Bridge.brand)
        }
    }
    LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        item {
            Text(stringResource(R.string.way_relay), style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(bottom = 4.dp))
            Text(stringResource(R.string.config_relay_hint), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(bottom = 8.dp))
        }
        item {
            val now = if (model.through == null) stringResource(R.string.through_straight) else throughName(model.through)
            row(null, { throughMark(model.through) }, stringResource(R.string.config_relay_default), stringResource(R.string.config_relay_default_line, now))
        }
        item { row(Store.STRAIGHT, { throughMark(null) }, stringResource(R.string.through_straight), null) }
        items(throughChoices(model).filterNotNull()) { id ->
            row(id, { throughMark(id) }, throughName(id), if (id == Ways.AUTO_FREE) stringResource(R.string.way_relay_auto_hint) else null)
        }
        if (others.isNotEmpty()) item {
            Text(stringResource(R.string.way_relay_yours), style = MaterialTheme.typography.labelMedium, color = Bridge.mutedForeground, modifier = Modifier.padding(start = 10.dp, top = 12.dp, bottom = 4.dp))
        }
        items(others, key = { it.id }) { s ->
            row(s.id, { throughMark(s.id, model) }, displayName(s), stringResource(R.string.config_relay_yours))
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

/** A config's path: you, its relay when it has one, and its server. */
@Composable
private fun configPathNodes(model: AppModel, server: Server): List<PathNode> = buildList {
    add(youNode(model))
    val relay = relayOf(model, server)
    if (relay != null) add(PathNode(stringResource(R.string.way_relay), throughName(relay, model), true) { throughMark(relay, model) })
    add(PathNode(stringResource(R.string.path_your_server), displayName(server), true) { server.country?.let { RoundFlag(it, 20.dp) } ?: Icon(Icons.Server, null, Modifier.size(16.dp), tint = Bridge.brand) })
}

/** A tile; an open one points down at its box. */
@Composable
internal fun SmartTile(on: Boolean, lead: @Composable () -> Unit, title: String, line: String, onClick: () -> Unit, open: Boolean, modifier: Modifier, onMore: (() -> Unit)? = null) {
    val notch = Bridge.brand.copy(alpha = 0.55f)
    Row(
        modifier
            .heightIn(min = 64.dp)
            // Drawn before the clip, so the point shows below the tile, over the gap to the box.
            .drawBehind {
                if (open) {
                    val w = 8.dp.toPx()
                    val path = androidx.compose.ui.graphics.Path().apply {
                        moveTo(size.width / 2 - w, size.height)
                        lineTo(size.width / 2 + w, size.height)
                        lineTo(size.width / 2, size.height + w)
                        close()
                    }
                    drawPath(path, notch)
                }
            }
            .clip(CardShape)
            .background(if (on) TileOn else Bridge.card)
            .border(1.dp, if (on || open) Bridge.brand.copy(alpha = 0.55f) else Bridge.border, CardShape)
            .clickable(onClick = onClick)
            .padding(start = 12.dp, end = if (onMore != null) 0.dp else 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(30.dp), contentAlignment = Alignment.Center) { lead() }
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(line, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        // Its settings, apart from the tap that puts the way in use.
        if (onMore != null) {
            val more = stringResource(R.string.more)
            Box(
                Modifier.size(40.dp).clip(CircleShape).clickable(onClick = onMore).semantics { contentDescription = more },
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Ellipsis, null, Modifier.size(18.dp), tint = Bridge.mutedForeground) }
        }
    }
}

internal val TileOn = Bridge.primary.copy(alpha = 0.16f)

@Composable
private fun SmartTile(on: Boolean, lead: @Composable () -> Unit, title: String, line: String, onClick: () -> Unit, trailing: (@Composable () -> Unit)?, modifier: Modifier) {
    Row(
        modifier
            .heightIn(min = 64.dp)
            .clip(CardShape)
            .background(if (on) TileOn else Bridge.card)
            .border(1.dp, if (on) Bridge.brand.copy(alpha = 0.55f) else Bridge.border, CardShape)
            .clickable(onClick = onClick)
            .padding(start = 12.dp, end = if (trailing != null) 0.dp else 2.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(30.dp), contentAlignment = Alignment.Center) { lead() }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(line, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        trailing?.invoke()
    }
}

/**
 * Free WARP's locations, in its box under the tiles: Fastest and Any country side by side, then
 * Iran and Psiphon's countries (two to a row where they fit), and what the chosen one means.
 */
@Composable
internal fun WarpLocations(model: AppModel) {
    // Only the server in use shows its location as picked: WARP and Firefox VPN never look picked together.
    val chosen = model.warpLocation.takeIf { model.warpSelected }
    val ping = model.health.delay.takeIf { model.throughWarp && it > 0 }
    Column(Modifier.boxCard(12.dp)) {
        Text(stringResource(R.string.warp_location), style = MaterialTheme.typography.labelMedium, color = Bridge.mutedForeground, modifier = Modifier.padding(start = 2.dp, bottom = 8.dp))
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LocationOption(chosen == Warp.FASTEST, FASTEST_MARK, stringResource(R.string.warp_fastest), stringResource(R.string.warp_fastest_note), Modifier.weight(1f), ping) { model.changeWarpLocation(Warp.FASTEST) }
            LocationOption(chosen == Warp.ANY, null, stringResource(R.string.warp_any), stringResource(R.string.warp_through_psiphon), Modifier.weight(1f), ping) { model.changeWarpLocation(Warp.ANY) }
        }
        HorizontalDivider(Modifier.padding(vertical = 12.dp), color = Bridge.border)
        // Two to a row, or one where "United Kingdom" wouldn't fit beside another (phones under about 380dp).
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val perRow = if (maxWidth < 330.dp) 1 else 2
            Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (row in Warp.LOCATIONS.drop(2).chunked(perRow)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (location in row) {
                            val fast = Warp.fullSpeedRegion(location) != null
                            val note = when {
                                location == Warp.IRAN -> stringResource(R.string.warp_only)
                                fast -> stringResource(R.string.warp_full_speed_note)
                                else -> "Psiphon"
                            }
                            CountryChip(chosen == location, Warp.flagCode(location), note, !Warp.usesPsiphon(location), Modifier.weight(1f), ping) { model.changeWarpLocation(location) }
                        }
                        if (row.size < perRow) Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
        SniRow(model, Modifier.padding(top = 12.dp))
        Row(Modifier.padding(top = 8.dp).fillMaxWidth().clip(ItemShape).background(Bridge.muted).padding(horizontal = 14.dp, vertical = 12.dp)) {
            Icon(Icons.Info, null, Modifier.padding(top = 1.dp).size(18.dp), tint = Bridge.brand)
            Spacer(Modifier.width(10.dp))
            Column {
                if (Warp.fullSpeedRegion(model.warpLocation) != null) {
                    Text(stringResource(R.string.warp_full_speed_hint), style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(6.dp))
                    Text(stringResource(R.string.warp_full_speed_fallback), style = MaterialTheme.typography.bodySmall, color = Bridge.foreground)
                } else if (Warp.usesPsiphon(model.warpLocation)) {
                    Text(stringResource(R.string.warp_psiphon_hint), style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(6.dp))
                    Text(stringResource(R.string.warp_fallback_hint), style = MaterialTheme.typography.bodySmall, color = Bridge.foreground)
                } else {
                    Text(stringResource(R.string.warp_auto_hint), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun LocationOption(on: Boolean, code: String?, title: String, note: String, modifier: Modifier, ping: Int?, onClick: () -> Unit) {
    Box(
        modifier
            .fillMaxHeight()
            .heightIn(min = 96.dp)
            .clip(CardShape)
            .background(if (on) TileOn else Color.Transparent)
            .border(1.dp, if (on) Bridge.brand.copy(alpha = 0.55f) else Bridge.border, CardShape)
            .selectable(on, role = Role.RadioButton, onClick = onClick)
            .padding(12.dp),
    ) {
        Column {
            RoundFlag(code, 28.dp)
            Spacer(Modifier.height(8.dp))
            Text(title, style = MaterialTheme.typography.titleSmall, color = if (on) Bridge.brand else Bridge.foreground)
            Text(note, style = MaterialTheme.typography.bodySmall)
        }
        if (on) {
            Row(Modifier.align(Alignment.TopEnd), verticalAlignment = Alignment.CenterVertically) {
                if (ping != null) {
                    PingText(ping)
                    Spacer(Modifier.width(6.dp))
                }
                Icon(Icons.Check, null, Modifier.size(20.dp), tint = Bridge.brand)
            }
        }
    }
}

@Composable
private fun CountryChip(on: Boolean, code: String, note: String, warpOnly: Boolean, modifier: Modifier, ping: Int?, onClick: () -> Unit) {
    Row(
        modifier
            .heightIn(min = 52.dp)
            .clip(ItemShape)
            .background(if (on) TileOn else Color.Transparent)
            .border(1.dp, if (on) Bridge.brand.copy(alpha = 0.55f) else Bridge.border, ItemShape)
            .selectable(on, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RoundFlag(code, 24.dp)
        Spacer(Modifier.width(9.dp))
        Column(Modifier.weight(1f)) {
            Text(countryName(code), style = MaterialTheme.typography.titleSmall, color = if (on) Bridge.brand else Bridge.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(note, style = MaterialTheme.typography.labelSmall, color = if (warpOnly) Bridge.brand else Bridge.mutedForeground, maxLines = 1)
        }
        if (on) {
            if (ping != null) {
                PingText(ping)
                Spacer(Modifier.width(6.dp))
            }
            Icon(Icons.Check, null, Modifier.size(16.dp), tint = Bridge.brand)
        }
    }
}

/** The tab's own source: how much is left, how it is doing, and what can be done with it. */
@Composable
internal fun SourcePanel(model: AppModel, subscription: Subscription?, servers: List<Server>, onMore: () -> Unit) {
    val context = LocalContext.current
    val usage = subscription?.usage
    BridgeCard(modifier = Modifier.padding(top = 2.dp), padding = PaddingValues(14.dp)) {
        if (usage != null) {
            val left = usage.left()
            val days = usage.daysLeft()
            val low = usage.total > 0 && usage.used.toFloat() / usage.total >= 0.9f
            Row(verticalAlignment = Alignment.Bottom) {
                if (left != null) {
                    Text(Formatter.formatShortFileSize(context, left), style = BigNumber, color = if (low) Bridge.warning else Bridge.foreground)
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (usage.total > 0) stringResource(R.string.left_of, Formatter.formatShortFileSize(context, usage.total)) else stringResource(R.string.left_only),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(bottom = 2.dp),
                    )
                } else {
                    Text(stringResource(R.string.stat_unlimited), style = BigNumber)
                }
                Spacer(Modifier.weight(1f))
                if (days != null) {
                    Text(if (days <= 0) stringResource(R.string.stat_ended) else days.toString(), style = BigNumber, color = if (days <= 3) Bridge.warning else Bridge.foreground)
                    if (days > 0) {
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.days_left_label), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(bottom = 2.dp))
                    }
                }
            }
            if (usage.total > 0) {
                Spacer(Modifier.height(10.dp))
                Box(Modifier.fillMaxWidth().height(5.dp).clip(CircleShape).background(Bridge.muted)) {
                    Box(Modifier.fillMaxWidth((usage.used.toFloat() / usage.total).coerceIn(0f, 1f)).height(5.dp).clip(CircleShape).background(if (low) Bridge.warning else Bridge.brand))
                }
            }
            Spacer(Modifier.height(10.dp))
        }
        val answering = servers.count { (it.delay ?: 0) > 0 }
        val parts = buildList {
            if (subscription == null) add(stringResource(R.string.manual_hint))
            if (subscription?.public == true) add(stringResource(R.string.public_hint))
            add(stringResource(R.string.responding, answering, servers.size))
            if (subscription != null && subscription.updatedAt > 0) add(stringResource(R.string.updated_when, DateUtils.getRelativeTimeSpanString(subscription.updatedAt).toString()))
        }
        Text(parts.joinToString(" "), style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (subscription != null) {
                FillButton(stringResource(R.string.sub_update), Icons.RefreshCw, { model.updateSubscription(subscription) }, Modifier.weight(1f), enabled = subscription.id !in model.updating)
            }
            FillButton(stringResource(R.string.test), Icons.Zap, { model.measure(servers) }, Modifier.weight(1f), enabled = servers.none { it.id in model.measuring })
            Box(Modifier.clip(ItemShape).background(Bridge.muted)) { IconAction(Icons.Ellipsis, stringResource(R.string.more), onMore) }
        }
    }
}

private val BigNumber @Composable get() = MaterialTheme.typography.titleLarge.copy(fontSize = 21.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold)

@Composable
internal fun ServerRow(model: AppModel, server: Server, source: String?, onPick: () -> Unit, onMore: () -> Unit) {
    val p = model.parse(server).getOrNull()
    val on = server.id == model.selected
    val dead = (server.delay ?: 1) <= 0
    val protocol = p?.let { protocolOf(it.kind) + if (it.usesXray) " + Xray" else "" }
    Row(
        Modifier.fillMaxWidth().padding(vertical = 1.dp).clip(ItemShape).background(if (on) Bridge.primary.copy(alpha = 0.16f) else Color.Transparent),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(Modifier.weight(1f).heightIn(min = 60.dp).clickable(onClick = onPick).padding(start = 10.dp, end = 2.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(26.dp), contentAlignment = Alignment.Center) { ServerFlag(server) }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    displayName(server),
                    style = MaterialTheme.typography.titleSmall,
                    color = if (on) Bridge.brand else if (dead) Bridge.mutedForeground else Bridge.foreground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val country = server.country?.let { countryName(it) }
                Text(source ?: listOfNotNull(protocol, country).joinToString(" · "), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (on) {
                Spacer(Modifier.width(6.dp))
                Icon(Icons.Check, null, Modifier.size(18.dp), tint = Bridge.brand)
            }
            Spacer(Modifier.width(8.dp))
            Ping(server, model)
        }
        IconAction(Icons.Ellipsis, stringResource(R.string.more), onMore)
    }
}

@Composable
internal fun LoadingRow() {
    Box(Modifier.fillMaxWidth().padding(vertical = 1.dp).height(60.dp).clip(ItemShape).background(shimmer(Bridge.card, Bridge.muted)))
}

@Composable
private fun NothingFound(title: String, line: String) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(title, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        Spacer(Modifier.height(4.dp))
        Text(line, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
    }
}

@Composable
private fun EmptyServers(model: AppModel, onAdd: () -> Unit, onPublic: () -> Unit) {
    val context = LocalContext.current
    BridgeCard(modifier = Modifier.padding(top = 4.dp), padding = PaddingValues(20.dp)) {
        Icon(Icons.Server, null, Modifier.size(28.dp), tint = Bridge.brand)
        Spacer(Modifier.height(12.dp))
        Text(stringResource(R.string.empty_title), style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(4.dp))
        Text(stringResource(R.string.empty_servers), style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FillButton(stringResource(R.string.menu_paste_short), Icons.ClipboardPaste, { pasteInto(context, model) }, Modifier.weight(1f))
            FillButton(stringResource(R.string.add_servers), Icons.Plus, onAdd, Modifier.weight(1f), primary = true)
        }
        Spacer(Modifier.height(8.dp))
        FillButton(stringResource(R.string.menu_public_short), Icons.Sparkles, onPublic, Modifier.fillMaxWidth())
    }
}

@Composable
private fun SheetTitle(title: String, line: String? = null) {
    Column(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (line != null) Text(line, style = MaterialTheme.typography.bodySmall.copy(fontFamily = GeistMono), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun SheetRow(icon: ImageVector, title: String, tint: Color = Bridge.brand, ink: Color = Bridge.foreground, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(ItemShape).clickable(onClick = onClick).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(22.dp), tint = tint)
        Spacer(Modifier.width(12.dp))
        Text(title, style = MaterialTheme.typography.titleSmall, color = ink)
    }
}

/** Remove, which asks for a second tap because it can't be undone. */
@Composable
private fun RemoveRow(title: String, onRemove: () -> Unit) {
    var armed by remember { mutableStateOf(false) }
    SheetRow(Icons.Trash2, if (armed) stringResource(R.string.tap_again_remove) else title, Bridge.destructive, Bridge.destructive) {
        if (armed) onRemove() else armed = true
    }
}

@Composable
private fun Fact(label: String, value: String, modifier: Modifier = Modifier, mono: Boolean = false) {
    Column(modifier) {
        Text(label, style = MaterialTheme.typography.bodySmall)
        Text(value, style = if (mono) MaterialTheme.typography.bodyMedium.copy(fontFamily = GeistMono) else MaterialTheme.typography.titleSmall)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ConfigSheet(model: AppModel, server: Server, source: String, onQr: () -> Unit, onDone: () -> Unit) {
    val context = LocalContext.current
    val p = model.parse(server).getOrNull()
    val delay = server.delay
    Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
        SheetTitle(displayName(server))
        Column(Modifier.fillMaxWidth().clip(ItemShape).background(Bridge.muted).padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Fact(stringResource(R.string.protocol), p?.let { protocolOf(it.kind) + if (it.usesXray) " + Xray" else "" } ?: "-", Modifier.weight(1f))
                Fact(stringResource(R.string.country), server.country?.let { countryName(it) } ?: "-", Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Fact(stringResource(R.string.ping), if (delay == null) "-" else if (delay <= 0) stringResource(R.string.delay_failed) else stringResource(R.string.delay_ms, delay), Modifier.weight(1f))
                Fact(stringResource(R.string.source), source, Modifier.weight(1f))
            }
            if (p != null) Fact(stringResource(R.string.address), "⁦${p.host}:${p.port}⁩", mono = true)
        }
        // "Advanced": this config's own relay, and its path drawn.
        var advanced by rememberSaveable(server.id) { mutableStateOf(false) }
        var relaySheet by remember { mutableStateOf(false) }
        Spacer(Modifier.height(4.dp))
        FoldKey(stringResource(R.string.advanced), advanced) { advanced = !advanced }
        if (advanced) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val own = model.serverRelays[server.id]
                val value = when (own) {
                    null -> stringResource(R.string.config_relay_default)
                    Store.STRAIGHT -> stringResource(R.string.through_straight)
                    else -> throughName(relayOf(model, server), model)
                }
                ChoiceRow(stringResource(R.string.way_relay), { throughMark(relayOf(model, server), model) }, value) { relaySheet = true }
                PathDiagram(configPathNodes(model, server))
            }
        }
        if (relaySheet) {
            ModalBottomSheet(onDismissRequest = { relaySheet = false }, containerColor = Bridge.popover) {
                ConfigRelaySheet(model, server) { relaySheet = false }
            }
        }
        Spacer(Modifier.height(8.dp))
        SheetRow(Icons.QrCode, stringResource(R.string.server_qr), onClick = onQr)
        SheetRow(Icons.Copy, stringResource(R.string.server_copy)) {
            copy(context, server.link)
            onDone()
        }
        RemoveRow(stringResource(R.string.remove)) {
            model.removeServer(server)
            onDone()
        }
    }
}

@Composable
private fun SourceSheet(model: AppModel, subscription: Subscription?, servers: List<Server>, onDone: () -> Unit) {
    val context = LocalContext.current
    Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
        SheetTitle(
            when {
                subscription == null -> stringResource(R.string.manual_configs)
                subscription.public -> stringResource(R.string.public_sub_name)
                else -> subscription.name
            },
            subscription?.url?.takeIf { !subscription.public && it.isNotEmpty() },
        )
        if (subscription != null && !subscription.public) {
            SheetRow(Icons.Copy, stringResource(R.string.sub_copy)) {
                copy(context, subscription.url)
                onDone()
            }
        }
        RemoveRow(stringResource(if (subscription != null && !subscription.public) R.string.remove_subscription else R.string.remove_all)) {
            if (subscription != null) model.removeSubscription(subscription) else servers.forEach { model.removeServer(it) }
            onDone()
        }
    }
}

/** What "Add servers" offers. */
@Composable
fun AddServersSheetContent(model: AppModel, onDone: () -> Unit, onEnter: () -> Unit, onPublic: () -> Unit, onScan: () -> Unit) {
    val context = LocalContext.current
    Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
        Text(stringResource(R.string.add_servers), style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(bottom = 8.dp))
        SettingRow(Icons.ClipboardPaste, stringResource(R.string.menu_paste), stringResource(R.string.menu_paste_hint), onClick = {
            onDone()
            pasteInto(context, model)
        })
        HorizontalDivider(color = Bridge.border)
        SettingRow(Icons.ScanLine, stringResource(R.string.menu_scan), stringResource(R.string.menu_scan_hint), onClick = {
            onDone()
            onScan()
        })
        HorizontalDivider(color = Bridge.border)
        SettingRow(Icons.Link2, stringResource(R.string.menu_enter), stringResource(R.string.menu_enter_hint), onClick = {
            onDone()
            onEnter()
        })
        HorizontalDivider(color = Bridge.border)
        SettingRow(Icons.Sparkles, stringResource(R.string.menu_public), stringResource(R.string.menu_public_hint), onClick = {
            onDone()
            onPublic()
        })
    }
}

/** The text field for a link or a subscription address. */
@Composable
fun EnterLinkDialog(onAdd: (String) -> Unit, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Bridge.popover,
        title = { Text(stringResource(R.string.enter_title), style = MaterialTheme.typography.titleLarge) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                placeholder = { Text(stringResource(R.string.enter_hint), color = Bridge.mutedForeground) },
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = GeistMono),
                minLines = 3,
                maxLines = 6,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Bridge.brand, unfocusedBorderColor = Bridge.input, cursorColor = Bridge.brand),
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = { PrimaryButton(stringResource(R.string.add), { onAdd(text) }, enabled = text.isNotBlank()) },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel), color = Bridge.mutedForeground) } },
    )
}

/** The warning before using public configs. */
@Composable
fun PublicConfigsDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Bridge.popover,
        icon = { Icon(Icons.TriangleAlert, null, tint = Bridge.warning) },
        title = { Text(stringResource(R.string.public_title), style = MaterialTheme.typography.titleLarge) },
        text = {
            Column {
                Text(stringResource(R.string.public_warning), style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(10.dp))
                Text(stringResource(R.string.public_how), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { PrimaryButton(stringResource(R.string.public_confirm), onConfirm) },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel), color = Bridge.mutedForeground) } },
    )
}

fun pasteInto(context: Context, model: AppModel) {
    val clip = context.getSystemService(ClipboardManager::class.java).primaryClip
    val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
    if (text.isNullOrBlank()) model.say(R.string.clipboard_empty) else model.addText(text)
}

fun copy(context: Context, text: String) {
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Bridge", text))
    // Android 13 and up show their own confirmation.
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) Toast.makeText(context, R.string.copied, Toast.LENGTH_SHORT).show()
}
