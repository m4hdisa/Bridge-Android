package io.github.m4hdisa.bridge.ui

import android.graphics.Bitmap
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.m4hdisa.bridge.AppModel
import io.github.m4hdisa.bridge.Fox
import io.github.m4hdisa.bridge.Hop
import io.github.m4hdisa.bridge.OwnRelay
import io.github.m4hdisa.bridge.Pings
import io.github.m4hdisa.bridge.R
import io.github.m4hdisa.bridge.Relay
import io.github.m4hdisa.bridge.VpnState
import io.github.m4hdisa.bridge.Warp
import io.github.m4hdisa.bridge.WayKind
import io.github.m4hdisa.bridge.Ways

private val GATE = PathParser().parsePathString("M3.5 5.5h17M6 9.5h12M8 5.5V20M16 5.5V20").toPath()
private val logos = HashMap<String, ImageBitmap?>()

/** A network's own logo from the assets, kept once drawn. */
@Composable
private fun SvgLogo(name: String, size: Dp) {
    val context = LocalContext.current
    val bitmap = remember(name) {
        logos.getOrPut(name) {
            runCatching {
                val svg = context.assets.open("logos/$name.svg").use { com.caverock.androidsvg.SVG.getFromInputStream(it) }
                // A logo with its own width and height would be drawn at that size, in a corner.
                svg.setDocumentWidth("100%")
                svg.setDocumentHeight("100%")
                val b = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
                svg.renderToCanvas(android.graphics.Canvas(b), android.graphics.RectF(0f, 0f, 96f, 96f))
                b.asImageBitmap()
            }.getOrNull()
        }
    }
    if (bitmap != null) Image(bitmap, null, Modifier.size(size)) else Icon(Icons.Globe, null, Modifier.size(size), tint = Bridge.mutedForeground)
}

/** A network's mark. Firefox VPN keeps its fox, never Firefox's own logo. */
@Composable
fun WayMark(kind: WayKind, size: Dp = 22.dp) {
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        when (kind) {
            WayKind.Warp -> Image(painterResource(R.drawable.ic_cloudflare), null, Modifier.size(width = size, height = size * 0.58f))
            WayKind.Firefox -> Text(FOX_EMOJI, fontSize = (size.value * 0.78f).sp)
            WayKind.Psiphon -> Box(Modifier.size(size).clip(CircleShape).background(Color(0xFFA3A9B5)), contentAlignment = Alignment.Center) {
                Text("P", fontSize = (size.value * 0.6f).sp, lineHeight = (size.value * 0.7f).sp, fontWeight = FontWeight.Bold, color = Bridge.background)
            }
            WayKind.Opera -> Canvas(Modifier.size(size)) {
                val u = this.size.width / 24
                drawOval(Color(0xFFFA3A4B), Offset(4 * u, 3 * u), Size(16 * u, 18 * u), style = Stroke(4 * u))
            }
            WayKind.VeePN -> SvgLogo("veepn", size)
            WayKind.OneVPN -> Image(painterResource(R.drawable.ic_onevpn), null, Modifier.size(size))
            WayKind.VpnGate -> Canvas(Modifier.size(size)) {
                scale(this.size.width / 24, Offset.Zero) { drawPath(GATE, Color(0xFF2BB3C0), style = Stroke(2.2f, cap = StrokeCap.Round, join = StrokeJoin.Round)) }
            }
            WayKind.Tor -> SvgLogo("tor", size)
            WayKind.Lantern -> SvgLogo("lantern", size)
            // Bridge's own simple mark in Proton's purple, not Proton's logo.
            WayKind.Proton -> Canvas(Modifier.size(size)) {
                val u = this.size.width / 24
                drawCircle(Color(0xFF6D4AFF))
                val v = Path().apply {
                    moveTo(7 * u, 8 * u)
                    lineTo(12 * u, 17 * u)
                    lineTo(17 * u, 8 * u)
                }
                drawPath(v, Color.White, style = Stroke(2.4f * u, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
    }
}

// ---------- places ----------

/** Somewhere a network can leave from; `flag` is what RoundFlag shows. */
class PlaceOption(val code: String, val flag: String?, val title: String, val line: String? = null, val ping: Int? = null)

/** Where a network can leave from: what it picks by itself first. Firefox VPN's countries go by ping; the others measure none. */
@Composable
fun placesOf(model: AppModel, kind: WayKind): List<PlaceOption> {
    val fastest = PlaceOption("", FASTEST_MARK, stringResource(R.string.way_fastest))
    val any = PlaceOption("", null, stringResource(R.string.way_any))
    return when (kind) {
        WayKind.Warp -> Warp.LOCATIONS.map {
            val note = if (Warp.fullSpeedRegion(it) != null) stringResource(R.string.warp_full_speed_note) else if (Warp.usesPsiphon(it)) stringResource(R.string.warp_through_psiphon) else stringResource(R.string.warp_only)
            PlaceOption(it, warpMarkCode(it), warpLocationName(it), note)
        }
        WayKind.Firefox -> listOf(PlaceOption("", RECOMMENDED_MARK, stringResource(R.string.fox_recommended), stringResource(R.string.fox_recommended_city))) +
            Pings.byPing(model.foxLocations) { it.pingMs }.map { l -> countryName(l.code).let { PlaceOption(l.code, l.code, it, Fox.cityOf(l, it), l.pingMs) } }
        WayKind.Psiphon -> listOf(any) + PSIPHON_COUNTRIES.map { PlaceOption(it, it, countryName(it)) }
        WayKind.Tor -> listOf(any) + Ways.TOR_COUNTRIES.map { PlaceOption(it, it, countryName(it)) }
        WayKind.Opera -> listOf(fastest) + Ways.OPERA_REGIONS.map {
            PlaceOption(it, null, stringResource(if (it == "EU") R.string.region_eu else if (it == "AM") R.string.region_am else R.string.region_as))
        }
        // Until Lantern gives its own list, the countries it offered from Iran.
        WayKind.Lantern -> listOf(fastest) + (model.offered[kind]?.map { it.code }?.distinct()?.ifEmpty { null } ?: Ways.LANTERN_COUNTRIES.takeIf { kind !in model.findingPlaces }.orEmpty()).map {
            PlaceOption(it, it, countryName(it))
        }
        WayKind.Proton -> listOf(fastest) + model.offered[kind].orEmpty().map { it.code }.distinct().map { PlaceOption(it, it, countryName(it)) }
        WayKind.VeePN, WayKind.OneVPN, WayKind.VpnGate -> listOf(fastest) + model.offered[kind].orEmpty().distinctBy { it.code }.map { p ->
            val country = p.country?.let { countryName(it) }
            PlaceOption(p.code, p.country, country ?: p.name, p.name.takeIf { country != null && it.isNotEmpty() && !it.equals(country, true) })
        }
    }
}

/** Psiphon's countries, the same ones Free WARP offers through it. */
val PSIPHON_COUNTRIES: List<String> = Warp.LOCATIONS.mapNotNull { Warp.psiphonRegion(it)?.ifEmpty { null } }.distinct()

@Composable
fun placeOption(model: AppModel, kind: WayKind, code: String): PlaceOption {
    val known = placesOf(model, kind).firstOrNull { it.code == code }
    if (known != null) return known
    // Its list isn't here yet.
    val country = code.take(2).uppercase()
    return PlaceOption(code, country, countryName(country))
}

// ---------- pickers ----------

/** What a sheet over the page is choosing. */
sealed interface WayPick {
    /** Where a way leaves from. */
    data class Place(val kind: WayKind) : WayPick

    /** What carries it, and where that leaves from. */
    data class RelayFor(val kind: WayKind) : WayPick
    data class RelayPlace(val kind: WayKind, val relay: WayKind) : WayPick

    /** The advanced connection: a part's network, and where it leaves from. */
    data class Part(val index: Int) : WayPick
    data class PartPlace(val index: Int) : WayPick
}

@Composable
private fun PickRow(on: Boolean, mark: @Composable () -> Unit, title: String, line: String?, ping: Int? = null, enabled: Boolean = true, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(ItemShape).background(if (on) TileOn else Color.Transparent)
            .selectable(on, enabled = enabled, role = Role.RadioButton, onClick = onClick).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(28.dp), contentAlignment = Alignment.Center) { mark() }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = if (on) Bridge.brand else if (enabled) Bridge.foreground else Bridge.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!line.isNullOrEmpty()) Text(line, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (ping != null && ping > 0) {
            Text(stringResource(R.string.delay_ms, ping), style = MaterialTheme.typography.labelMedium, color = delayColor(ping), maxLines = 1)
            Spacer(Modifier.width(8.dp))
        }
        if (on) Icon(Icons.Check, null, Modifier.size(18.dp), tint = Bridge.brand)
    }
}

/** The sheet for `pick`; `onPick` opens another one, or closes it with null. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WaySheet(model: AppModel, pick: WayPick?, onPick: (WayPick?) -> Unit) {
    if (pick == null) return
    ModalBottomSheet(onDismissRequest = { onPick(null) }, containerColor = Bridge.popover) { WaySheetContent(model, pick, onPick) }
}

@Composable
internal fun WaySheetContent(model: AppModel, pick: WayPick, onPick: (WayPick?) -> Unit) {
    when (pick) {
        is WayPick.Place -> Places(model, pick.kind, model.placeOf(pick.kind)) {
            model.changePlace(pick.kind, it)
            onPick(null)
        }
        is WayPick.RelayPlace -> Places(model, pick.relay, model.relays[pick.kind]?.location.orEmpty()) {
            model.changeRelay(pick.kind, Relay(pick.relay, location = it))
            onPick(null)
        }
        is WayPick.PartPlace -> Places(model, model.chain[pick.index].kind, model.chain[pick.index].location) {
            model.changeChain(model.chain.mapIndexed { i, h -> if (i == pick.index) h.copy(location = it) else h })
            onPick(null)
        }
        is WayPick.RelayFor -> Relays(model, pick.kind, onPick)
        is WayPick.Part -> Networks(model, pick.index, onPick)
    }
}

@Composable
private fun SheetTitle(text: String, line: String? = null) {
    Column(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 10.dp)) {
        Text(text, style = MaterialTheme.typography.titleLarge)
        if (line != null) Text(line, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun Places(model: AppModel, kind: WayKind, chosen: String, onChoose: (String) -> Unit) {
    LaunchedEffect(kind) { if (kind == WayKind.Firefox) model.loadFox() else model.findPlaces(kind) }
    val places = placesOf(model, kind)
    LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        item { SheetTitle(kind.label, stringResource(R.string.way_location)) }
        items(places, key = { it.code }) { p ->
            PickRow(p.code == chosen, { RoundFlag(p.flag, 24.dp) }, p.title, p.line, p.ping) { onChoose(p.code) }
        }
        if (places.size == 1) item {
            val busy = kind in model.findingPlaces || kind == WayKind.Firefox && model.foxError == null
            Text(stringResource(if (busy) R.string.way_getting_places else R.string.way_places_failed), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(12.dp))
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

/** Whether a network can be a part of the way: Firefox VPN needs an account signed in. */
fun usable(model: AppModel, kind: WayKind) = when (kind) {
    WayKind.Firefox -> model.foxAccounts?.any { it.ready } == true
    WayKind.Proton -> model.protonUser != null
    else -> true
}

fun failedInTest(model: AppModel, kind: WayKind): Boolean = model.wayTest?.takeIf { !it.running }?.verdict?.failed?.contains(kind) == true

@Composable
private fun networkLine(model: AppModel, kind: WayKind): String? = when {
    kind == WayKind.Firefox -> stringResource(if (usable(model, kind)) R.string.way_uses_data else R.string.way_needs_account)
    kind == WayKind.Proton && !usable(model, kind) -> stringResource(R.string.proton_needs_account)
    failedInTest(model, kind) -> stringResource(R.string.way_failed_test)
    else -> null
}

@Composable
private fun Relays(model: AppModel, kind: WayKind, onPick: (WayPick?) -> Unit) {
    LaunchedEffect(Unit) { model.loadFox() }
    val now = model.relays[kind] ?: Relay.AUTO
    // Firefox VPN goes straight unless told otherwise; Lantern only ever does.
    val auto = kind != WayKind.Firefox && kind !in Ways.ALONE
    fun choose(r: Relay) {
        model.changeRelay(kind, r)
        onPick(null)
    }
    LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        item { SheetTitle(stringResource(R.string.way_relay), if (kind == WayKind.Warp) stringResource(R.string.way_relay_warp_hint) else null) }
        now.kind?.takeIf { it != WayKind.Warp }?.let { relay ->
            item {
                ChoiceRow(stringResource(R.string.way_relay_location), placeOption(model, relay, now.location)) { onPick(WayPick.RelayPlace(kind, relay)) }
                Spacer(Modifier.height(8.dp))
            }
        }
        if (auto) item { PickRow(now.auto, { Icon(Icons.Sparkles, null, Modifier.size(20.dp), tint = Bridge.brand) }, stringResource(R.string.way_relay_auto), stringResource(R.string.way_relay_auto_hint)) { choose(Relay.AUTO) } }
        item { PickRow(now.none || !auto && now.auto, { DirectionalIcon(Icons.ArrowRight, null, Modifier.size(20.dp)) }, stringResource(R.string.way_relay_none), stringResource(R.string.way_relay_none_hint)) { choose(Relay.NONE) } }
        items(model.ways.filter { Ways.canNest(it, kind) }) { k ->
            PickRow(now.kind == k, { WayMark(k) }, k.label, networkLine(model, k), enabled = usable(model, k)) { choose(Relay(k, location = if (now.kind == k) now.location else "")) }
        }
        // The user's own v2ray servers, as on Windows; Lantern never runs inside anything.
        val own = if (kind in Ways.ALONE) emptyList() else model.servers.filter { OwnRelay.usable(it) }
        if (own.isNotEmpty()) item {
            Spacer(Modifier.height(10.dp))
            SheetTitle(stringResource(R.string.way_relay_yours), stringResource(R.string.way_relay_yours_hint))
        }
        items(own, key = { it.id }) { s ->
            PickRow(now.server == s.id, { val c = s.country; if (c != null) RoundFlag(c, 20.dp) else Icon(Icons.Server, null, Modifier.size(20.dp), tint = Bridge.mutedForeground) }, s.name, null) { choose(Relay(server = s.id)) }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun Networks(model: AppModel, index: Int, onPick: (WayPick?) -> Unit) {
    LaunchedEffect(Unit) { model.loadFox() }
    LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        item { SheetTitle(stringResource(if (index == 0) R.string.way_relay else R.string.chain_tunnel)) }
        // Lantern can carry another tunnel, but never runs inside one; Proton VPN only inside one that carries UDP.
        val inner = model.chain[1].kind
        val outer = model.chain[0].kind
        items(model.ways.filter { if (index == 0) inner !in Ways.NEEDS_UDP || it in Ways.CARRIES_UDP || it == inner else it !in Ways.ALONE && (it !in Ways.NEEDS_UDP || outer in Ways.CARRIES_UDP) }) { k ->
            PickRow(model.chain[index].kind == k, { WayMark(k) }, k.label, networkLine(model, k), enabled = usable(model, k)) {
                val here = model.chain[index]
                val other = model.chain[1 - index]
                // The same network twice adds nothing: then the two change places.
                val (mine, its) = if (other.kind == k) other to here else (if (here.kind == k) here else Hop(k)) to other
                model.changeChain(if (index == 0) listOf(mine, its) else listOf(its, mine))
                onPick(null)
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

/** A setting with the place chosen at its end; opens its sheet. */
@Composable
fun ChoiceRow(label: String, place: PlaceOption, onClick: () -> Unit) = ChoiceRow(label, { RoundFlag(place.flag, 20.dp) }, place.title, onClick)

@Composable
fun ChoiceRow(label: String, mark: @Composable () -> Unit, value: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(ItemShape).background(Bridge.muted).clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        mark()
        Spacer(Modifier.width(8.dp))
        Text(value, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 130.dp))
        Spacer(Modifier.width(4.dp))
        Icon(Icons.ChevronDown, null, Modifier.size(16.dp), tint = Bridge.mutedForeground)
    }
}

// ---------- the path on the dashboard ----------

/**
 * The way traffic takes, from this phone to where it leaves. Tapping the end chooses the country;
 * in Pro the relay shows too and can be chosen. The line only moves while connecting.
 */
@Composable
fun ConnectionPath(model: AppModel, onPick: (WayPick) -> Unit) {
    val kind = Ways.kindOf(model.selected)
    val starting = model.status == VpnState.Status.Starting
    val hops = (if (model.running) model.liveHops.ifEmpty { null } else model.trying.takeIf { starting }) ?: model.chosenHops
    if (hops.isEmpty()) return
    val relay = kind?.let { model.relays[it] }
    // Psiphon after WARP is Free WARP's own doing, not a relay.
    val relayed = kind != null && hops.size == 2 && hops[1].kind == kind
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        val you = stringResource(R.string.way_you)
        Node(Modifier.semantics { contentDescription = you }) {
            if (model.homeCountry != null) RoundFlag(model.homeCountry, 22.dp) else Icon(Icons.Smartphone, null, Modifier.size(17.dp), tint = Bridge.mutedForeground)
        }
        if (model.pro && kind != null && kind !in Ways.ALONE && !relayed) {
            PathLine(starting, model.running, Modifier.weight(1f))
            val label = stringResource(R.string.way_relay)
            Node(Modifier.clickable { onPick(WayPick.RelayFor(kind)) }.semantics { contentDescription = label }, pickable = true) {
                if (relay?.server != null) Icon(Icons.Server, null, Modifier.size(16.dp), tint = Bridge.brand)
                else if (kind != WayKind.Firefox && relay?.none != true) Icon(Icons.Sparkles, null, Modifier.size(16.dp), tint = Bridge.brand) else DirectionalIcon(Icons.ArrowRight, null, Modifier.size(16.dp))
            }
        }
        hops.forEachIndexed { i, hop ->
            PathLine(starting, model.running, Modifier.weight(1f))
            val pick = if (!model.pro || model.selected == Ways.AUTO_FREE) null else if (kind == null) WayPick.Part(i) else if (relayed && i == 0) WayPick.RelayFor(kind) else null
            Node((if (pick != null) Modifier.clickable { onPick(pick) } else Modifier).semantics { contentDescription = hop.kind.label }, pickable = pick != null) { WayMark(hop.kind, 20.dp) }
        }
        PathLine(starting, model.running, Modifier.weight(1f))
        ExitChip(model, kind, onPick)
    }
}

@Composable
private fun Node(modifier: Modifier = Modifier, pickable: Boolean = false, content: @Composable () -> Unit) {
    Box(
        Modifier.size(34.dp).clip(CircleShape).background(Bridge.muted).border(1.dp, if (pickable) Bridge.brand.copy(alpha = 0.5f) else Bridge.border, CircleShape).then(modifier),
        contentAlignment = Alignment.Center,
    ) { content() }
}

@Composable
private fun PathLine(moving: Boolean, on: Boolean, modifier: Modifier) {
    // The animation only exists while connecting, so a connected or idle dashboard isn't drawn over and over.
    val at = if (moving) rememberInfiniteTransition(label = "path").animateFloat(0f, 1f, infiniteRepeatable(tween(1_100, easing = LinearEasing), RepeatMode.Restart), label = "at") else null
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Canvas(modifier.height(34.dp).padding(horizontal = 3.dp)) {
        val y = size.height / 2
        val w = size.width
        val thick = 2.dp.toPx()
        drawLine(if (on) Bridge.brand else Bridge.input, Offset(0f, y), Offset(w, y), thick, StrokeCap.Round)
        if (at != null) {
            val middle = (if (rtl) 1 - at.value else at.value) * w * 1.6f - w * 0.3f
            drawLine(Brush.horizontalGradient(listOf(Color.Transparent, Bridge.brand, Color.Transparent), middle - w * 0.3f, middle + w * 0.3f), Offset(0f, y), Offset(w, y), thick, StrokeCap.Round)
        }
    }
}

/** Where traffic leaves; tapping it chooses another country. */
@Composable
private fun ExitChip(model: AppModel, kind: WayKind?, onPick: (WayPick) -> Unit) {
    val pick: WayPick? = when {
        kind == null -> WayPick.PartPlace(1).takeIf { model.chain[1].kind != WayKind.Warp }
        // Inside a relay WARP has no countries of its own.
        kind == WayKind.Warp && model.relays[kind].let { it?.kind != null || it?.server != null } -> null
        else -> WayPick.Place(kind)
    }
    val place = when {
        pick == null -> PlaceOption("", null, stringResource(R.string.way_any))
        kind == null -> placeOption(model, model.chain[1].kind, model.chain[1].location)
        else -> placeOption(model, kind, model.placeOf(kind))
    }
    // Connected, the flag is where it really leaves.
    val country = model.health.country?.takeIf { model.liveHops.isNotEmpty() }
    val label = stringResource(R.string.way_location)
    Row(
        Modifier.heightIn(min = 40.dp).widthIn(max = 128.dp).clip(CircleShape).background(Bridge.muted).border(1.dp, if (pick != null) Bridge.brand.copy(alpha = 0.5f) else Bridge.border, CircleShape)
            .then(if (pick != null) Modifier.clickable(onClickLabel = label) { onPick(pick) } else Modifier).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RoundFlag(country ?: place.flag, 20.dp)
        Spacer(Modifier.width(6.dp))
        Text(place.title, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        if (pick != null) {
            Spacer(Modifier.width(2.dp))
            Icon(Icons.ChevronDown, null, Modifier.size(14.dp), tint = Bridge.mutedForeground)
        }
    }
}

// ---------- the path in a box ----------

/** One stop on a drawn path: its mark, what it is (You, Relay, Tunnel, Leaves) and its name; lit ones are Bridge's parts. */
class PathNode(val role: String, val name: String, val lit: Boolean, val mark: @Composable () -> Unit)

/** A still drawing of the path, from this phone to where traffic leaves, each stop named under it. */
@Composable
fun PathDiagram(nodes: List<PathNode>, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().clip(ItemShape).background(Bridge.background).border(1.dp, Bridge.border, ItemShape).padding(start = 6.dp, end = 6.dp, top = 12.dp, bottom = 8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        nodes.forEachIndexed { i, n ->
            if (i > 0) PathLine(false, true, Modifier.weight(1f))
            Column(Modifier.width(60.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Node(Modifier.semantics { contentDescription = "${n.role} ${n.name}" }, pickable = n.lit) { n.mark() }
                Spacer(Modifier.height(4.dp))
                Text(n.role, style = MaterialTheme.typography.labelSmall, color = if (n.lit) Bridge.brand else Bridge.foreground, maxLines = 1)
                Text(n.name, style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Normal), color = Bridge.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** The first stop of every path: this phone, with the home country's flag when it is known. */
@Composable
fun youNode(model: AppModel): PathNode {
    val home = model.homeCountry
    return PathNode(stringResource(R.string.way_you), home?.let { countryName(it) }.orEmpty(), false) {
        if (home != null) RoundFlag(home, 20.dp) else Icon(Icons.Smartphone, null, Modifier.size(17.dp), tint = Bridge.mutedForeground)
    }
}

/** A free way's path: you, its relay when it has one, the way itself, and where it leaves. */
@Composable
fun wayPathNodes(model: AppModel, kind: WayKind): List<PathNode> {
    val relay = (model.relays[kind] ?: Relay.AUTO).let { if (kind in Ways.ALONE) Relay.NONE else it }
    val server = relay.server?.let { id -> model.servers.firstOrNull { it.id == id } }
    // Firefox VPN goes straight unless a relay is chosen; "automatic" means none for it.
    val hasRelay = !relay.none && (relay.kind != null || server != null || kind != WayKind.Firefox)
    val insideRelay = relay.kind != null || server != null
    val relayName = stringResource(R.string.way_relay)
    return buildList {
        add(youNode(model))
        if (hasRelay) {
            val chosen = relay.kind
            add(
                when {
                    server != null -> PathNode(relayName, server.name, true) { Icon(Icons.Server, null, Modifier.size(16.dp), tint = Bridge.brand) }
                    chosen != null -> PathNode(relayName, chosen.label, true) { WayMark(chosen, 20.dp) }
                    else -> PathNode(relayName, stringResource(R.string.way_relay_auto), true) { Icon(Icons.Sparkles, null, Modifier.size(16.dp), tint = Bridge.brand) }
                },
            )
        }
        add(PathNode(stringResource(R.string.chain_tunnel), kind.label, true) { WayMark(kind, 20.dp) })
        // Inside a relay WARP has no countries of its own.
        val place = if (kind == WayKind.Warp && insideRelay) PlaceOption("", null, stringResource(R.string.way_any)) else placeOption(model, kind, model.placeOf(kind))
        add(PathNode(stringResource(R.string.path_leaves), place.title, false) { RoundFlag(place.flag, 20.dp) })
    }
}

/** The advanced connection's path: you, its relay, its tunnel, and where the tunnel leaves. */
@Composable
fun chainPathNodes(model: AppModel): List<PathNode> {
    val outer = model.chain[0]
    val inner = model.chain[1]
    val place = if (inner.kind == WayKind.Warp) PlaceOption("", null, stringResource(R.string.way_any)) else placeOption(model, inner.kind, inner.location)
    return listOf(
        youNode(model),
        PathNode(stringResource(R.string.way_relay), outer.kind.label, true) { WayMark(outer.kind, 20.dp) },
        PathNode(stringResource(R.string.chain_tunnel), inner.kind.label, true) { WayMark(inner.kind, 20.dp) },
        PathNode(stringResource(R.string.path_leaves), place.title, false) { RoundFlag(place.flag, 20.dp) },
    )
}
