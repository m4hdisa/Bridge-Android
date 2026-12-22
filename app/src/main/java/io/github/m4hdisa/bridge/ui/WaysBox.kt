package io.github.m4hdisa.bridge.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.text.format.DateUtils
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.core.content.ContextCompat
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.m4hdisa.bridge.AppModel
import io.github.m4hdisa.bridge.OwnRelay
import io.github.m4hdisa.bridge.Server
import io.github.m4hdisa.bridge.Store
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import io.github.m4hdisa.bridge.Hop
import io.github.m4hdisa.bridge.Proton
import io.github.m4hdisa.bridge.R
import io.github.m4hdisa.bridge.Relay
import io.github.m4hdisa.bridge.SiteCheck
import io.github.m4hdisa.bridge.VpnState
import io.github.m4hdisa.bridge.WayKind
import io.github.m4hdisa.bridge.WayTest
import io.github.m4hdisa.bridge.WayTry
import io.github.m4hdisa.bridge.Ways

/** Inside a sheet a way's box drops its own card, since the sheet already is one. */
internal val LocalInSheet = staticCompositionLocalOf { false }

/** A way's box: a card of its own in place, or plain inside a sheet. */
@Composable
internal fun Modifier.boxCard(padding: Dp): Modifier =
    if (LocalInSheet.current) fillMaxWidth().padding(vertical = 4.dp)
    else fillMaxWidth().padding(top = 4.dp, bottom = 8.dp).clip(CardShape).background(Bridge.card).border(1.dp, Bridge.brand.copy(alpha = 0.35f), CardShape).padding(padding)

/** A way's box, opened from its tile on the Free page. */
@Composable
private fun OpenBox(content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier.boxCard(8.dp),
    verticalArrangement = Arrangement.spacedBy(4.dp),
    content = content,
)

/** A text key in the brand colour that shows or hides the part under it, its chevron turning. */
@Composable
internal fun FoldKey(label: String, open: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 44.dp).clip(ItemShape).clickable(onClick = onClick).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = Bridge.brand, modifier = Modifier.weight(1f))
        Icon(Icons.ChevronDown, null, Modifier.size(16.dp).rotate(if (open) 180f else 0f), tint = Bridge.brand)
    }
}

/** "Advanced": what carries a way (its relay), and the path drawn; folded until asked for. */
@Composable
private fun AdvancedPart(model: AppModel, kind: WayKind, onPick: (WayPick) -> Unit) {
    var open by rememberSaveable(kind) { mutableStateOf(false) }
    FoldKey(stringResource(R.string.advanced), open) { open = !open }
    if (open) {
        RelayRow(model, kind, onPick)
        PathDiagram(wayPathNodes(model, kind))
    }
}

/** Free WARP's "Advanced", under its locations: its relay (none, or Firefox VPN when the user picks it) and the path. */
@Composable
internal fun WarpAdvanced(model: AppModel, onPick: (WayPick) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) { AdvancedPart(model, WayKind.Warp, onPick) }
}

private fun lineOf(kind: WayKind) = when (kind) {
    WayKind.Psiphon -> R.string.way_psiphon
    WayKind.Opera -> R.string.way_opera
    WayKind.VeePN -> R.string.way_veepn
    WayKind.OneVPN -> R.string.way_onevpn
    WayKind.VpnGate -> R.string.way_vpngate
    WayKind.Lantern -> R.string.way_lantern
    WayKind.Proton -> R.string.way_proton
    else -> R.string.way_tor
}

private fun moreOf(kind: WayKind) = when (kind) {
    WayKind.Psiphon -> R.string.way_psiphon_more
    WayKind.Opera -> R.string.way_opera_more
    WayKind.VeePN -> R.string.way_veepn_more
    WayKind.OneVPN -> R.string.way_onevpn_more
    WayKind.VpnGate -> R.string.way_vpngate_more
    WayKind.Lantern -> R.string.way_lantern_more
    WayKind.Proton -> R.string.way_proton_more
    else -> R.string.way_tor_more
}

/** What the tile and the dashboard say about the free way in use: where it leaves from, or the two tunnels. */
@Composable
fun wayTitle(model: AppModel): String = Ways.kindOf(model.selected)?.label ?: stringResource(if (model.selected == Ways.AUTO_FREE) R.string.auto_free_name else R.string.chain_title)

@Composable
fun wayLine(model: AppModel): String {
    if (model.selected == Ways.AUTO_FREE) return autoFreeLine(model)
    val kind = Ways.kindOf(model.selected) ?: return chainName(model.chain)
    return placeOption(model, kind, model.placeOf(kind)).title
}

/** "WARP › Opera": outer first, as the traffic meets them; kept left to right in Persian too. */
fun chainName(hops: List<Hop>) = "⁦${hops.joinToString(" › ") { it.kind.label }}⁩"

/** Free, automatic: the way it went through while connected, otherwise what it does. */
@Composable
fun autoFreeLine(model: AppModel): String =
    model.chosenHops.takeIf { it.isNotEmpty() }?.let { stringResource(R.string.auto_now, chainName(it)) } ?: stringResource(R.string.auto_free_line)

/** What a free way's tile says under its name: where it leaves from, or what it still needs. */
@Composable
internal fun wayTileLine(model: AppModel, kind: WayKind): String = when {
    failedInTest(model, kind) -> stringResource(R.string.way_failed_test)
    kind == WayKind.Proton && model.protonUser == null -> stringResource(R.string.proton_needs_account)
    else -> placeOption(model, kind, model.placeOf(kind)).title
}

/** One free network's box under the tiles: its account, location and relay, and what it is. */
@Composable
internal fun WayDetails(model: AppModel, kind: WayKind, onPick: (WayPick) -> Unit) {
    OpenBox {
        Column(Modifier.fillMaxWidth().padding(4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(lineOf(kind)), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(horizontal = 4.dp))
            if (kind == WayKind.Proton) ProtonAccount(model)
            if (kind != WayKind.Proton || model.protonUser != null) ChoiceRow(stringResource(R.string.way_location), placeOption(model, kind, model.placeOf(kind))) { onPick(WayPick.Place(kind)) }
            AdvancedPart(model, kind, onPick)
            val udp = if (kind == WayKind.Psiphon || kind == WayKind.VpnGate || kind == WayKind.Proton) "" else " " + stringResource(R.string.way_no_udp)
            Text(stringResource(moreOf(kind)) + udp, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 4.dp))
            if (kind == WayKind.Tor) TorBridges(model)
        }
    }
}

/** Free, automatic: what it tries, in what order. */
@Composable
internal fun AutoFreeBox(model: AppModel) {
    OpenBox {
        Column(Modifier.fillMaxWidth().padding(4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.auto_free_more), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 4.dp))
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                for (kind in Ways.autoOrder(null).filter { it in model.ways || it == WayKind.Warp }) WayMark(kind, 20.dp)
            }
        }
    }
}

/** The advanced connection's box: its two tunnels, and pairs that tend to work. */
@Composable
internal fun ChainDetails(model: AppModel, onPick: (WayPick) -> Unit) {
    OpenBox {
        Column(Modifier.fillMaxWidth().padding(4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.chain_hint), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 4.dp))
            model.chain.forEachIndexed { i, hop ->
                ChoiceRow(stringResource(if (i == 0) R.string.way_relay else R.string.chain_tunnel), { WayMark(hop.kind, 20.dp) }, hop.kind.label) { onPick(WayPick.Part(i)) }
                if (hop.kind != WayKind.Warp) ChoiceRow(stringResource(if (i == 0) R.string.way_relay_location else R.string.way_location), placeOption(model, hop.kind, hop.location)) { onPick(WayPick.PartPlace(i)) }
            }
            var path by rememberSaveable { mutableStateOf(false) }
            FoldKey(stringResource(R.string.show_path), path) { path = !path }
            if (path) PathDiagram(chainPathNodes(model))
            Text(stringResource(R.string.chain_good), style = MaterialTheme.typography.labelMedium, color = Bridge.mutedForeground, modifier = Modifier.padding(start = 4.dp, top = 6.dp))
            Ways.PRESETS.forEachIndexed { i, (outer, inner) ->
                if (usable(model, outer) && usable(model, inner) && outer in model.ways && inner in model.ways) {
                    val on = model.chain[0].kind == outer && model.chain[1].kind == inner
                    Preset(on, outer, inner, stringResource(WHY[i])) { if (!on) model.changeChain(listOf(Hop(outer), Hop(inner))) }
                }
            }
        }
    }
}

private val WHY = listOf(R.string.way_why_0, R.string.way_why_1, R.string.way_why_2, R.string.way_why_3, R.string.way_why_4, R.string.way_why_5)

@Composable
private fun Preset(on: Boolean, outer: WayKind, inner: WayKind, why: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(ItemShape).background(if (on) TileOn else Color.Transparent).clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Marks(listOf(outer, inner))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(chainName(listOf(Hop(outer), Hop(inner))), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(why, style = MaterialTheme.typography.bodySmall, maxLines = 2)
        }
        if (on) Icon(Icons.Check, null, Modifier.size(16.dp), tint = Bridge.brand)
    }
}

@Composable
private fun Marks(kinds: List<WayKind>) {
    Row(Modifier.width(50.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) { kinds.forEach { WayMark(it, 20.dp) } }
}

/** What carries a way to its network. */
@Composable
internal fun RelayRow(model: AppModel, kind: WayKind, onPick: (WayPick) -> Unit) {
    val relay = model.relays[kind] ?: Relay.AUTO
    val chosen = relay.kind
    val server = relay.server?.let { id -> model.servers.firstOrNull { it.id == id } }
    ChoiceRow(
        stringResource(R.string.way_relay),
        {
            if (relay.server != null) Icon(Icons.Server, null, Modifier.size(18.dp), tint = Bridge.brand)
            else if (chosen != null) WayMark(chosen, 20.dp)
            else if (relay.none) DirectionalIcon(Icons.ArrowRight, null, Modifier.size(18.dp))
            else Icon(Icons.Sparkles, null, Modifier.size(18.dp), tint = Bridge.brand)
        },
        server?.name ?: chosen?.label ?: stringResource(if (relay.none) R.string.way_relay_none else R.string.way_relay_auto),
    ) { onPick(WayPick.RelayFor(kind)) }
}

/** Signing in to Proton VPN with the user's own account; the password goes to Proton's sign-in once and isn't kept. */
@Composable
private fun ProtonAccount(model: AppModel) {
    val user = model.protonUser
    if (user != null) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.proton_signed_in, user), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            OutlineButton(stringResource(R.string.proton_sign_out), { model.protonSignOut() }, height = 34.dp)
        }
        return
    }
    val step = model.protonStep
    // The e-mail and the code survive a turn of the screen; the password is never saved anywhere.
    var email by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var code by rememberSaveable { mutableStateOf("") }
    val field = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr, color = Bridge.foreground)
    val note = MaterialTheme.typography.bodySmall
    if (step is Proton.Step.NeedCode) {
        if (step.again) Text(stringResource(R.string.proton_code_again), style = note, color = Bridge.warning, modifier = Modifier.padding(horizontal = 4.dp))
        fun send() {
            model.protonCode(code)
            code = ""
        }
        // Visible and not digits only: a recovery code has letters too.
        OutlinedTextField(
            code, { code = it.filter { c -> !c.isWhitespace() }.take(40) }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.proton_code)) }, textStyle = field, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { if (code.length >= 6) send() }),
        )
        PrimaryButton(stringResource(R.string.proton_code_send), { send() }, Modifier.fillMaxWidth(), enabled = code.length >= 6)
        OutlineButton(stringResource(R.string.cancel), { model.protonCancel() }, Modifier.fillMaxWidth())
        return
    }
    if (step is Proton.Step.NeedCheck) ProtonCheck(step.url, step.proxyPort, { token, type -> model.protonChecked(token, type) }) { model.protonCancel() }
    val working = step is Proton.Step.Working || step is Proton.Step.Routing || step is Proton.Step.NeedCheck
    val viaContext = LocalContext.current
    val viaStore = remember { Store(viaContext) }
    val ownRelays = remember { viaStore.servers.filter { OwnRelay.usable(it) } }
    var via by remember { mutableStateOf(viaStore.protonSignInVia.let { v -> if (v.startsWith("server:") && ownRelays.none { "server:${it.id}" == v }) "auto" else v }) }
    fun signIn() {
        if (working || email.isBlank() || password.isEmpty()) return
        model.protonSignIn(email, password, via)
        password = ""
    }
    OutlinedTextField(
        email, { email = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.proton_email)) }, textStyle = field, singleLine = true, enabled = !working,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, autoCorrectEnabled = false, imeAction = ImeAction.Next),
    )
    OutlinedTextField(
        password, { password = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.proton_password)) }, textStyle = field, singleLine = true, enabled = !working,
        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            TextButton({ showPassword = !showPassword }) { Text(stringResource(if (showPassword) R.string.password_hide else R.string.password_show), color = Bridge.brand) }
        },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { signIn() }),
    )
    ProtonSignInVia(via, ownRelays, enabled = !working) { v -> via = v; viaStore.protonSignInVia = v }
    if (step is Proton.Step.Failed) Text(stringResource(R.string.proton_failed, protonWhy(step)), style = note, color = Bridge.warning, modifier = Modifier.padding(horizontal = 4.dp))
    val context = LocalContext.current
    if (step is Proton.Step.Failed && protonLocked(step)) Text(
        stringResource(R.string.proton_unlock),
        style = note,
        color = Bridge.brand,
        modifier = Modifier.padding(horizontal = 4.dp).clickable {
            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://proton.me/support/appeal-abuse")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        },
    )
    if (step is Proton.Step.Routing) {
        // Which of Bridge's ways is being tried now; opening one can take a while.
        step.via?.let { Text(stringResource(R.string.proton_routing_via, it), style = note, modifier = Modifier.padding(horizontal = 4.dp)) }
        Text(stringResource(R.string.proton_routing_slow), style = note, color = Bridge.mutedForeground, modifier = Modifier.padding(horizontal = 4.dp))
    }
    PrimaryButton(stringResource(if (step is Proton.Step.Routing) R.string.proton_routing else if (working) R.string.proton_signing_in else R.string.proton_sign_in), { signIn() }, Modifier.fillMaxWidth(), enabled = !working && email.isNotBlank() && password.isNotEmpty())
    if (working) OutlineButton(stringResource(R.string.cancel), { model.protonCancel() }, Modifier.fillMaxWidth())
    Text(
        stringResource(R.string.proton_create),
        style = note,
        color = Bridge.brand,
        modifier = Modifier.padding(horizontal = 4.dp).clickable {
            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://account.proton.me/signup?plan=free&product=vpn")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        },
    )
    Text(stringResource(R.string.proton_create_note), style = note, modifier = Modifier.padding(horizontal = 4.dp))
}

/** What the sign-in goes through: Automatic, the user's own internet, one of Bridge's ways or one of their configs. */
@Composable
private fun ProtonSignInVia(via: String, own: List<Server>, enabled: Boolean, onPick: (String) -> Unit) {
    val choices = listOf("auto" to stringResource(R.string.proton_via_auto), "direct" to stringResource(R.string.proton_via_direct)) +
        listOf(WayKind.Warp, WayKind.Psiphon, WayKind.Lantern, WayKind.Tor).map { it.id to it.label } +
        own.map { "server:${it.id}" to it.name }
    var open by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
        Text(stringResource(R.string.proton_via), style = MaterialTheme.typography.bodySmall, color = Bridge.muted)
        Box {
            Text(
                (choices.firstOrNull { it.first == via }?.second ?: choices[0].second) + "  ▾",
                style = MaterialTheme.typography.bodyMedium,
                color = if (enabled) Bridge.brand else Bridge.muted,
                modifier = Modifier.padding(vertical = 6.dp).clickable(enabled = enabled) { open = true },
            )
            DropdownMenu(open, { open = false }) {
                for ((value, name) in choices) DropdownMenuItem(text = { Text(name) }, onClick = { open = false; onPick(value) })
            }
        }
        Text(stringResource(R.string.proton_via_note), style = MaterialTheme.typography.bodySmall, color = Bridge.muted)
    }
}

/** Proton locked the account itself ("unusual activity"): waiting, an appeal or another account helps, not another try. */
private fun protonLocked(f: Proton.Step.Failed): Boolean = f.code == 2028 && Regex("unusual activity|limited access", RegexOption.IGNORE_CASE).containsMatchIn(f.why)

/** Why signing in didn't work, in the user's language where Proton gave a known number; else Proton's own words. */
@Composable
private fun protonWhy(f: Proton.Step.Failed): String = when (f.code) {
    8002 -> stringResource(R.string.proton_err_password)
    2028 -> stringResource(if (protonLocked(f)) R.string.proton_err_locked else R.string.proton_err_too_many)
    12087 -> stringResource(R.string.proton_err_check)
    5003, 5005 -> stringResource(R.string.proton_err_app)
    Proton.UNREACHABLE -> stringResource(R.string.proton_err_unreachable)
    Proton.TIMED_OUT -> stringResource(R.string.proton_err_timed_out)
    else -> f.why
}

/**
 * Proton's own check that a person is signing in, on Proton's page. The page reports the result
 * with a message to its window, which Bridge listens for. The page loads through the same way in
 * as the sign-in (`proxyPort`): Proton's site is filtered in Iran, and its token only counts from
 * the address the sign-in comes from.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun ProtonCheck(url: String, proxyPort: Int?, onDone: (String, String) -> Unit, onCancel: () -> Unit) {
    var asking by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val proxied = proxyPort != null && WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)
    // The override is for every WebView in the app: it goes when the check does.
    DisposableEffect(proxied) {
        onDispose {
            if (proxied) runCatching { ProxyController.getInstance().clearProxyOverride(ContextCompat.getMainExecutor(context)) {} }
        }
    }
    // The whole screen, as Proton's own app shows it: the check page sizes itself to the window.
    // Back or a tap outside asks first, so the sign-in isn't lost by mistake.
    Dialog(onDismissRequest = { asking = true }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(Bridge.card).systemBarsPadding().imePadding().padding(8.dp)) {
            Text(stringResource(R.string.proton_check), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(6.dp))
            problem?.let { Text(stringResource(R.string.proton_check_error, it), style = MaterialTheme.typography.bodySmall, color = Bridge.warning, modifier = Modifier.padding(horizontal = 6.dp)) }
            AndroidView(
                factory = { context ->
                    WebView(context).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        // As Proton's own app (HV3DialogFragment): the page's own viewport, no zoomed-out wide one,
                        // which drew the check small and made dragging its puzzle scroll the page instead.
                        overScrollMode = android.view.View.OVER_SCROLL_NEVER
                        layoutParams = android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
                        webChromeClient = android.webkit.WebChromeClient()
                        // The check's own parts (the captcha) come from other sites and need their cookies.
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                        val main = android.os.Handler(android.os.Looper.getMainLooper())
                        // Proton's check page sends its answer to AndroidInterface.dispatch when the app has one,
                        // as Proton's own Android apps do (protoncore_android, HV3DialogFragment).
                        addJavascriptInterface(
                            object {
                                @JavascriptInterface
                                fun dispatch(text: String) {
                                    val o = runCatching { org.json.JSONObject(text) }.getOrNull() ?: return
                                    when (o.optString("type")) {
                                        "CLOSE" -> main.post { onCancel() }
                                        "ERROR" -> {
                                            val p = o.optJSONObject("payload")
                                            val why = (p?.optString("message") ?: o.optString("message")).orEmpty().ifEmpty { "?" }.take(200)
                                            main.post { problem = why }
                                        }
                                        "HUMAN_VERIFICATION_SUCCESS" -> {
                                            val p = o.optJSONObject("payload") ?: return
                                            val token = p.optString("token")
                                            if (token.isNotEmpty()) main.post { onDone(token, p.optString("type").ifEmpty { "captcha" }) }
                                        }
                                    }
                                }
                            },
                            "AndroidInterface",
                        )
                        webViewClient = WebViewClient()
                        // Not embedded, as in Proton's own Linux app: solved as a full page, the check records its
                        // answer on Proton's token, which the program then sends back. theme 1 is dark, like Bridge.
                        val page = url + (if ('?' in url) "&" else "?") + "theme=1&vpn=true"
                        if (proxied) {
                            // Loaded only once the override is in place, so nothing goes out straight.
                            ProxyController.getInstance().setProxyOverride(
                                ProxyConfig.Builder().addProxyRule("socks5://127.0.0.1:$proxyPort").build(),
                                ContextCompat.getMainExecutor(context),
                            ) { loadUrl(page) }
                        } else {
                            loadUrl(page)
                        }
                    }
                },
                onRelease = { web ->
                    web.stopLoading()
                    web.destroy()
                },
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
            OutlineButton(stringResource(R.string.cancel), { asking = true }, Modifier.fillMaxWidth())
        }
        if (asking) {
            AlertDialog(
                onDismissRequest = { asking = false },
                containerColor = Bridge.popover,
                text = { Text(stringResource(R.string.proton_stop_question), style = MaterialTheme.typography.bodyMedium) },
                confirmButton = { TextButton({ asking = false; onCancel() }) { Text(stringResource(R.string.proton_stop), color = Bridge.warning) } },
                dismissButton = { TextButton({ asking = false }) { Text(stringResource(R.string.proton_keep_going), color = Bridge.foreground) } },
            )
        }
    }
}

/** The user's own Tor bridges, one a line; empty uses the ones the Tor Project suggests. */
@Composable
private fun TorBridges(model: AppModel) {
    var text by remember(model.torBridges) { mutableStateOf(model.torBridges.joinToString("\n")) }
    Text(stringResource(R.string.tor_bridges), style = MaterialTheme.typography.labelMedium, color = Bridge.mutedForeground, modifier = Modifier.padding(start = 4.dp))
    OutlinedTextField(
        text,
        { text = it },
        Modifier.fillMaxWidth(),
        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = GeistMono, textDirection = TextDirection.Ltr, color = Bridge.foreground),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
        minLines = 2,
        maxLines = 5,
    )
    Text(stringResource(R.string.tor_bridges_hint), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 4.dp))
    if (text.trim() != model.torBridges.joinToString("\n")) OutlineButton(stringResource(R.string.tor_bridges_save), { model.changeTorBridges(text) })
}

// ---------- the full test ----------

/** The full test: what it does, how far it is, and what it showed about this internet. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TestBox(model: AppModel, onUsed: () -> Unit) {
    val test = model.wayTest
    val running = test?.running == true
    OpenBox {
        Column(Modifier.padding(6.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.test_hint), style = MaterialTheme.typography.bodySmall)
            val off = model.status == VpnState.Status.Stopped
            Text(stringResource(if (off) R.string.test_cost else R.string.test_disconnect), style = MaterialTheme.typography.bodySmall, color = if (off) Bridge.mutedForeground else Bridge.warning)
            if (running) {
                val total = test!!.tries.size
                val done = test.tries.count { it.state !in GOING }
                LinearProgressIndicator({ if (total == 0) 0f else done.toFloat() / total }, Modifier.fillMaxWidth().height(5.dp).clip(CircleShape), color = Bridge.brand, trackColor = Bridge.muted)
                Text(
                    if (test.step == WayTest.Step.Hold) stringResource(R.string.test_holding) else stringResource(R.string.test_running, num(done), num(total)),
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlineButton(stringResource(R.string.test_stop), { model.stopWayTest() }, Modifier.fillMaxWidth(), icon = Icons.X)
            } else {
                PrimaryButton(stringResource(if (test == null) R.string.test_start else R.string.test_again), { model.startWayTest() }, Modifier.fillMaxWidth(), icon = Icons.Gauge, enabled = off)
            }
            if (test != null) {
                val good = test.tries.withIndex().filter { it.value.score > 0 }.sortedByDescending { it.value.score }
                if (!running && good.isEmpty()) Text(stringResource(if (test.stopped) R.string.test_stopped else R.string.test_none), style = MaterialTheme.typography.bodySmall, color = Bridge.warning)
                if (good.isNotEmpty()) {
                    Text(stringResource(R.string.test_ways), style = MaterialTheme.typography.labelMedium, color = Bridge.mutedForeground)
                    for ((i, w) in good.take(5)) TryRow(w, !running && i == test.best, !running) {
                        model.useWay(w.hops)
                        onUsed()
                    }
                }
                if (!running && good.isNotEmpty()) {
                    val v = test.verdict
                    HorizontalDivider(color = Bridge.border)
                    Text(stringResource(R.string.test_verdict), style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(R.string.test_tunnels), style = MaterialTheme.typography.labelMedium, color = Bridge.mutedForeground)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { v.tunnels.forEach { FitChip(it, Bridge.success) } }
                    if (v.relays.isNotEmpty() || v.noRelayNeeded) {
                        Text(stringResource(R.string.test_relays), style = MaterialTheme.typography.labelMedium, color = Bridge.mutedForeground)
                        if (v.relays.isEmpty()) Text(stringResource(R.string.test_no_relay), style = MaterialTheme.typography.bodySmall)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { v.relays.forEach { FitChip(it.copy(nested = false), Bridge.success) } }
                    }
                    if (v.failed.isNotEmpty()) {
                        Text(stringResource(R.string.test_failed), style = MaterialTheme.typography.labelMedium, color = Bridge.mutedForeground)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { v.failed.forEach { FitChip(WayTest.Fit(it, null, false, 0.0), Bridge.destructive) } }
                    }
                }
            }
        }
    }
}

private val GOING = setOf(WayTry.State.Waiting, WayTry.State.Connecting, WayTry.State.Measuring, WayTry.State.Holding)

/** A number in the app's own digits. */
@Composable
private fun num(value: Int) = String.format(LocalConfiguration.current.locales[0], "%d", value)

@Composable
private fun mbps(value: Double) = stringResource(R.string.test_mbps, if (value >= 10) num(value.toInt()) else String.format(LocalConfiguration.current.locales[0], "%.1f", value))

@Composable
private fun FitChip(fit: WayTest.Fit, dot: Color) {
    Row(Modifier.clip(CircleShape).background(Bridge.muted).padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(dot))
        Spacer(Modifier.width(6.dp))
        WayMark(fit.kind, 16.dp)
        Spacer(Modifier.width(6.dp))
        val extra = listOfNotNull(fit.mbps?.let { mbps(it) }, if (fit.nested) stringResource(R.string.test_nested) else null)
        Text((listOf(fit.kind.label) + extra).joinToString(" · "), style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun TryRow(w: WayTry, best: Boolean, usable: Boolean, onUse: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(ItemShape).background(if (best) TileOn else Bridge.muted).clickable(enabled = usable, onClick = onUse).padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Marks(w.hops.map { it.kind })
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(chainName(w.hops) + if (best) " · ${stringResource(R.string.test_best)}" else "", style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (best) Bridge.brand else Bridge.foreground)
            val open = w.sites.count { it.state == SiteCheck.State.Ok }
            val parts = listOfNotNull(w.mbps?.let { mbps(it) }, w.pingMs?.let { stringResource(R.string.delay_ms, it) })
            Text(parts.joinToString(" · "), style = MaterialTheme.typography.bodySmall, maxLines = 2)
            Text(stringResource(R.string.test_sites, num(open), num(w.sites.size)), style = MaterialTheme.typography.bodySmall, maxLines = 2)
            Text(stringResource(if (w.udp) R.string.test_udp else R.string.test_no_udp), style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        w.exit?.let { RoundFlag(it, 20.dp) }
        if (usable) {
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.test_use), style = MaterialTheme.typography.labelLarge, color = Bridge.brand)
        }
    }
}

/** The test's line on its tile: how far it is, or how the last one came out. */
@Composable
internal fun testLine(model: AppModel): String {
    val test = model.wayTest ?: return stringResource(R.string.test_hint)
    if (test.running) return stringResource(R.string.test_running, num(test.tries.count { it.state !in GOING }), num(test.tries.size))
    val best = test.tries.getOrNull(test.best) ?: return stringResource(R.string.test_failed)
    return stringResource(R.string.test_last, DateUtils.getRelativeTimeSpanString(test.finishedAt, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString(), chainName(best.hops))
}
