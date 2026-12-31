package ru.relay.app

import android.app.Activity
import android.os.Build
import android.os.Bundle
import androidx.activity.*
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.ui.platform.LocalContext
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.lifecycle.compose.*
import ru.relay.design.*

class MainActivity : ComponentActivity() {
    private val model by viewModels<RelayModel>()
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        fadeLaunchScreen()
        setContent {
            val s by model.screen.collectAsStateWithLifecycle()
            LaunchedEffect(s.light) {
                val style=if(s.light) SystemBarStyle.light(0,0) else SystemBarStyle.dark(0)
                enableEdgeToEdge(style,style)
            }
            RelayTheme(s.light,s.accent) {
                Home(s,model)
            }
        }
    }
    override fun onResume() { super.onResume(); model.resume() }
}

@Composable
private fun Home(s: Screen,m: RelayModel) {
    var dialog by rememberSaveable { mutableStateOf("") }
    var initialTab by rememberSaveable { mutableIntStateOf(3) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var paste by remember { mutableStateOf(false) }
    var address by rememberSaveable { mutableStateOf("") }
    val p=Colors.current
    val ctx=LocalContext.current
    var pendingAfterVpn by remember { mutableStateOf<(() -> Unit)?>(null) }
    var autoAskedVpn by rememberSaveable { mutableStateOf(false) }
    var waitingNotifPerm by remember { mutableStateOf(false) }
    val notifications=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        waitingNotifPerm = false
    }
    val vpnConsent=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val next = pendingAfterVpn
        pendingAfterVpn = null
        if(res.resultCode == Activity.RESULT_OK) {
            m.activateSystemProxy { ok ->
                if(ok) next?.invoke()
                else m.notice(s.t("Не удалось включить прокси Android.","Could not enable Android proxy."))
            }
        } else {
            m.notice(s.t("Разрешите «Прокси Android», чтобы браузер и приложения работали через Relay.","Allow Android proxy so browsers and apps use Relay."))
        }
    }
    val globalAllowed = !s.vpnSupported && s.permitted && s.rules.excluded.isEmpty()
    fun ensureSystemProxy(after: (() -> Unit)? = null) {
        if(s.active) { after?.invoke(); return }
        if(globalAllowed || s.vpnPrepared) {
            m.activateSystemProxy { ok ->
                if(ok) after?.invoke()
                else m.notice(s.t("Не удалось применить прокси Android.","Could not apply Android proxy."))
            }
            return
        }
        val intent = ProxyVpnService.prepareIntent(ctx)
        if(intent != null) {
            pendingAfterVpn = after
            vpnConsent.launch(intent)
        } else if(s.vpnSupported) {
            m.activateSystemProxy { ok -> if(ok) after?.invoke() }
        } else {
            m.notice(s.t("Включите прокси Android в настройках Relay.","Enable Android proxy in Relay settings."))
            initialTab=3
            dialog = "settings"
        }
    }
    LaunchedEffect(waitingNotifPerm, s.running, s.paused, s.active, globalAllowed, s.vpnSupported, s.vpnPrepared, s.rules.system, s.busy) {
        if(!waitingNotifPerm && !autoAskedVpn && s.hasProxy && s.running && !s.paused && !s.busy && s.rules.system && !s.active && !globalAllowed && s.vpnSupported && !s.vpnPrepared) {
            autoAskedVpn = true
            ensureSystemProxy()
        }
    }
    fun editor(fromClipboard: Boolean=false) {
        paste=fromClipboard
        m.notice("")
        dialog="edit"
    }
    val settings={ initialTab=3;m.notice("");dialog="settings" }
    val close={ m.notice("");dialog="" }
    val focus=androidx.compose.ui.platform.LocalFocusManager.current
    fun choose(index: Int) {
        focus.clearFocus()
        m.notice("")
        tab=index
    }
    val motion=LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val moving=motion.value.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) && dialog.isEmpty() && tab==0
    fun launch(item: Service?,website: Boolean) {
        val url = address.takeIf { item==null }.orEmpty()
        if(!s.hasProxy && (website || s.installed.containsKey(item?.pkg))) editor()
        else if(website && s.running && !s.paused && !s.active) {
            if(s.rules.system && (globalAllowed || s.vpnSupported)) ensureSystemProxy { m.open(item,true,url) }
            else {
                m.notice(s.t("Включите «Прокси Android» в настройках.","Enable Android proxy in Settings."))
                settings()
            }
        }
        else m.open(item,website,url)
    }
    BackHandler(tab!=0 && dialog.isEmpty()) { choose(0) }
    BackHandler(dialog.isNotEmpty()) {
        if(!s.busy) close() else if(dialog=="edit") m.cancelCheck()
    }
    val saved: ()->Unit = {
        close()
        choose(0)
        autoAskedVpn=false
        if(Build.VERSION.SDK_INT>=33 && ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)!=android.content.pm.PackageManager.PERMISSION_GRANTED) {
            waitingNotifPerm=true
            notifications.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    val page=dialog.ifEmpty { "main" }
    AnimatedContent(page,modifier=Modifier.fillMaxSize().background(p.bg),transitionSpec={
        val d=if(targetState=="main") -1 else 1
        (slideInHorizontally(tween(300)){it*d/4}+fadeIn(tween(210))) togetherWith
            (slideOutHorizontally(tween(265)){-it*d/5}+fadeOut(tween(165)))
    },label="page") { destination ->
        when(destination) {
            "settings" -> Settings(s,m,close,{ ensureSystemProxy() },initialTab)
            "help" -> Help(s,close)
            "edit" -> Editor(s,m,paste,close,saved)
            "shortcuts" -> EditShortcuts(s,close)
            else -> Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                AnimatedContent(tab,Modifier.weight(1f).fillMaxWidth(),transitionSpec={
                    val d=if(targetState>initialState)1 else -1
                    (slideInHorizontally(tween(255)){it*d/9}+fadeIn(tween(210))) togetherWith
                        (slideOutHorizontally(tween(205)){-it*d/9}+fadeOut(tween(145)))
                },label="tab") { index ->
                    when(index) {
                        0 -> Dashboard(s,m,moving,::editor,{dialog="shortcuts"},
                            { item -> launch(item,item.pkg !in s.installed) }) {
                            if(s.hasProxy && s.running && s.rules.system && !s.active && !s.busy) {
                                val prompt=when {
                                    !globalAllowed && s.vpnSupported -> s.t("Разрешить прокси Android","Allow Android proxy")
                                    !globalAllowed -> s.t("Нужно разрешение ADB","ADB permission required")
                                    else -> s.t("Применить прокси Android","Apply Android proxy")
                                }
                                TextButton(onClick={
                                    if(globalAllowed || s.vpnSupported) ensureSystemProxy() else settings()
                                }) { Text(prompt) }
                            }
                        }
                        3 -> SettingsMenu(s) { section ->
                            m.notice("")
                            if(section<0) dialog="help"
                            else { initialTab=section; dialog="settings" }
                        }
                        else -> Catalog(s,index==2,address,{address=it},::launch)
                    }
                }
                Navigation(s,tab,::choose)
            }
        }
    }
}
