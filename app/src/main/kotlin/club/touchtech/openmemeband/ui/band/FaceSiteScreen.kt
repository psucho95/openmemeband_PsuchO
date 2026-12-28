package club.touchtech.openmemeband.ui.band

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import club.touchtech.openmemeband.R
import club.touchtech.openmemeband.diagnostics.LogBook
import club.touchtech.openmemeband.features.FileJob
import club.touchtech.openmemeband.features.SiteFiles
import club.touchtech.openmemeband.ui.components.BandCard
import club.touchtech.openmemeband.ui.components.ListRow
import club.touchtech.openmemeband.ui.components.OmbTopBar
import club.touchtech.openmemeband.ui.components.PillButton
import club.touchtech.openmemeband.ui.components.PillStyle
import club.touchtech.openmemeband.ui.nav.Route
import club.touchtech.openmemeband.ui.nav.nav
import club.touchtech.openmemeband.ui.settings.findActivity
import club.touchtech.openmemeband.ui.setup.SetupViewModel
import club.touchtech.openmemeband.ui.theme.Omb
import org.json.JSONObject

/**
 * The m0tral face site in the app's browser. The user signs in there by hand (band address and a
 * code from the Telegram bot); a face downloaded from it goes to the band instead of the phone.
 */
@Composable
fun FaceSiteScreen(vm: FacesAppsViewModel = viewModel(), setup: SetupViewModel = viewModel()) {
    val navigator = nav
    val context = LocalContext.current
    val job by vm.job.collectAsStateWithLifecycle()
    val jobFrom by vm.jobFrom.collectAsStateWithLifecycle()
    val fileName by vm.fileName.collectAsStateWithLifecycle()
    val confirm by vm.confirm.collectAsStateWithLifecycle()
    val setupState by setup.state.collectAsStateWithLifecycle()
    CollectBandMessages(vm.messages)
    val address by rememberUpdatedState(setupState.band?.address)

    // The install question is shown here too: leaving the screen answers no.
    val activity = context.findActivity()
    DisposableEffect(vm) {
        vm.onScreenShown()
        onDispose { vm.onScreenGone(recreating = activity?.isChangingConfigurations == true) }
    }

    var picking by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        picking?.onReceiveValue(uris.toTypedArray().takeIf { it.isNotEmpty() })
        picking = null
    }

    var url by rememberSaveable { mutableStateOf(homePage(context) ?: SiteFiles.LOGIN_URL) }
    var failed by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var canGoBack by remember { mutableStateOf(false) }
    var web by remember { mutableStateOf<WebView?>(null) }
    var made by remember { mutableIntStateOf(0) }
    LaunchedEffect(made) {
        withFrameNanos { }
        web = siteWebView(
            context,
            vm,
            bandAddress = { address },
            onPage = { view, now ->
                if (SiteFiles.isSite(now)) url = now
                canGoBack = view.canGoBack()
            },
            onLoading = { loading = it },
            onFailed = { failed = true },
            onPick = { answer, types, many ->
                picking?.onReceiveValue(null)
                picking = answer
                LogBook.i("Face site asks for a file to upload (several: $many)")
                runCatching { pick.launch(types) }.onFailure {
                    picking = null
                    answer.onReceiveValue(null)
                }
            },
            onGone = {
                web = null
                loading = false
                failed = true
            },
        ).apply { loadUrl(url) }
    }
    val page = web
    DisposableEffect(page) {
        onDispose {
            (page?.parent as? ViewGroup)?.removeView(page)
            page?.stopLoading()
            page?.destroy()
        }
    }
    BackHandler(enabled = page != null && canGoBack && !failed) { page?.goBack() }

    Column(Modifier.fillMaxSize().background(Omb.colors.surface).windowInsetsPadding(WindowInsets.statusBars)) {
        OmbTopBar(stringResource(R.string.site_title), onBack = { navigator.back() }) {
            address?.let { address ->
                PillButton(stringResource(R.string.site_copy_address), { copy(context, address) }, style = PillStyle.TEXT, content = Omb.colors.primary)
            }
        }
        if (job != FileJob.Idle && jobFrom == Route.FaceSite) {
            Box(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 8.dp)) { JobCard(job, fileName, vm::clearResult) }
        }
        Box(Modifier.fillMaxWidth().weight(1f).windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))) {
            if (page != null) key(page) { AndroidView(factory = { page }, modifier = Modifier.fillMaxSize()) }
            if (failed) {
                Column(Modifier.fillMaxSize().background(Omb.colors.surface).padding(16.dp)) {
                    BandCard(stringResource(R.string.site_title), where = null) {
                        ListRow(
                            title = stringResource(R.string.site_failed_title),
                            subtitle = stringResource(R.string.store_failed_sub),
                            trailing = {
                                PillButton(stringResource(R.string.store_retry), {
                                    failed = false
                                    loading = true
                                    if (page != null) page.reload() else made++
                                })
                            },
                        )
                    }
                }
            } else if (page == null || (loading && !canGoBack && page.progress < 30)) {
                StoreLoading()
            }
        }
    }
    confirm?.let { ask -> UntrustedFileSheet(ask.file, onInstall = { vm.answerConfirm(true) }, onCancel = { vm.answerConfirm(false) }) }
}

private fun copy(context: Context, address: String) {
    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("MAC", address))
}

/** The page the site opened after the last sign-in, so the next visit starts there; null before that. */
private fun homePage(context: Context): String? = prefs(context).getString(HOME, null)?.takeIf(SiteFiles::isHome)

private fun prefs(context: Context) = context.getSharedPreferences("face_site", Context.MODE_PRIVATE)

private const val HOME = "home"

/** Puts the band's address in the sign-in page's empty address field; signing in stays the user's tap. */
private fun fillAddress(address: String): String = """(function(){var f=[].filter.call(document.querySelectorAll('input'),function(i){return /^AA:BB/i.test(i.placeholder)&&!i.value})[0];
if(!f)return;f.value=${JSONObject.quote(address.uppercase())};f.dispatchEvent(new Event('input',{bubbles:true}));f.dispatchEvent(new Event('change',{bubbles:true}))})()"""

/** Keeps the last few files the page makes itself: many pages drop them right after the click. */
private const val KEEP_BLOBS = """(function(){if(window.__mbaBlobs)return;var m=window.__mbaBlobs=new Map(),make=URL.createObjectURL;
URL.createObjectURL=function(b){var u=make.call(URL,b);if(b instanceof Blob){m.set(u,b);if(m.size>4)m.delete(m.keys().next().value)}return u}})()"""

private const val BRIDGE = "MbaFile"

/** Sends the file behind a blob: or data: address to the app as a data: address. */
private fun readBlob(url: String): String = """(async function(){try{var u=${JSONObject.quote(url)},b=(window.__mbaBlobs&&window.__mbaBlobs.get(u))||await(await fetch(u)).blob();
var r=new FileReader();r.onload=function(){$BRIDGE.postMessage(r.result)};r.onerror=function(){$BRIDGE.postMessage('')};r.readAsDataURL(b)}catch(e){$BRIDGE.postMessage('')}})()"""

@SuppressLint("SetJavaScriptEnabled", "RequiresFeature")
private fun siteWebView(
    context: Context,
    vm: FacesAppsViewModel,
    bandAddress: () -> String?,
    onPage: (WebView, String) -> Unit,
    onLoading: (Boolean) -> Unit,
    onFailed: () -> Unit,
    onPick: (ValueCallback<Array<Uri>>, Array<String>, Boolean) -> Unit,
    onGone: () -> Unit,
): WebView {
    val web = WebView(context)
    web.settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        allowFileAccess = false
        // It may be a page laid out for a computer.
        useWideViewPort = true
        loadWithOverviewMode = true
        builtInZoomControls = true
        displayZoomControls = false
    }
    val origins = setOf("https://miwatch.de", "https://*.miwatch.de")
    var name: String? = null
    val bridged = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
    if (bridged) {
        WebViewCompat.addWebMessageListener(web, BRIDGE, origins) { _, message, origin, isMainFrame, _ ->
            // Only what the app itself asked for: a page can't start an install by posting here.
            val wanted = name ?: return@addWebMessageListener
            if (!isMainFrame || !SiteFiles.isSite(origin.toString()) || message.type != WebMessageCompat.TYPE_STRING) return@addWebMessageListener
            name = null
            vm.installFromPage(message.data.orEmpty(), wanted, Route.FaceSite)
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) WebViewCompat.addDocumentStartJavaScript(web, KEEP_BLOBS, origins)
    }
    web.setDownloadListener { url, userAgent, disposition, mime, length ->
        val file = URLUtil.guessFileName(url, disposition, mime)
        LogBook.i("Face site download: ${url.substringBefore(':')}, type $mime, $length bytes")
        if (!SiteFiles.isSite(web.url)) return@setDownloadListener
        if (url.startsWith("blob:") || url.startsWith("data:")) {
            if (bridged) {
                name = if (url.startsWith("blob:")) "" else file
                web.evaluateJavascript(readBlob(url), null)
            } else {
                vm.siteDownloadUnsupported()
            }
        } else {
            vm.installFromSite(url, file, userAgent, web.url, Route.FaceSite)
        }
    }
    web.webChromeClient = object : WebChromeClient() {
        override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
            // Pages name file endings (.face) as often as types; the phone's picker knows only types.
            val types = params.acceptTypes.orEmpty().flatMap { it.split(',') }.map { it.trim() }.filter { it.isNotEmpty() }
            val usable = types.isNotEmpty() && types.all { it.contains('/') }
            onPick(callback, if (usable) types.toTypedArray() else arrayOf("*/*"), params.mode == FileChooserParams.MODE_OPEN_MULTIPLE)
            return true
        }
    }
    web.webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (!request.isForMainFrame || SiteFiles.isSite(request.url.toString())) return false
            openOutside(context, request.url)
            return true
        }

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) = onLoading(true)

        override fun onPageFinished(view: WebView, url: String) {
            onLoading(false)
            onPage(view, url)
            if (SiteFiles.isHome(url)) prefs(context).edit { putString(HOME, url) }
            if (SiteFiles.isLogin(url)) bandAddress()?.let { view.evaluateJavascript(fillAddress(it), null) }
            // So signing in lasts even if the phone stops the app right after.
            CookieManager.getInstance().flush()
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) = onPage(view, url)

        // The session ran out: start again from signing in. The sign-in page itself never sends you round.
        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (!request.isForMainFrame || (response.statusCode != 401 && response.statusCode != 403)) return
            LogBook.w("Face site: HTTP ${response.statusCode}")
            if (SiteFiles.isLogin(request.url.toString()) || !SiteFiles.isSite(request.url.toString())) return
            prefs(context).edit { remove(HOME) }
            view.post { view.loadUrl(SiteFiles.LOGIN_URL) }
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            // A download ends the page load too, as "aborted": the page behind it is still fine.
            if (request.isForMainFrame && error.errorCode != ERROR_UNKNOWN) {
                onLoading(false)
                onFailed()
            }
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            LogBook.w("Face site: the page's process ${if (detail.didCrash()) "crashed" else "was stopped"}")
            onGone()
            return true
        }
    }
    return web
}

/** The Telegram bot, or a site elsewhere: in its own app. */
private fun openOutside(context: Context, uri: Uri) {
    val target = if (uri.scheme == "tg" || uri.scheme == "https" || uri.scheme == "http") uri else return
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, target.toString().toUri()).addCategory(Intent.CATEGORY_BROWSABLE))
    } catch (_: ActivityNotFoundException) {
    }
}
