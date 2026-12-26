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
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.*
import ru.relay.design.*

class MainActivity : ComponentActivity() {
    private val model by viewModels<RelayModel>()
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val s by model.screen.collectAsStateWithLifecycle()
            LaunchedEffect(s.light) {
                val style=if(s.light) SystemBarStyle.light(0,0) else SystemBarStyle.dark(0)
                enableEdgeToEdge(style,style)
            }
            var intro by rememberSaveable { mutableStateOf(savedInstanceState==null && android.animation.ValueAnimator.areAnimatorsEnabled()) }
            RelayTheme(s.light,s.accent) {
                Box(Modifier.fillMaxSize()) {
                    Home(s,model)
                    if(intro) Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                        Entrance(true) { intro=false }
                    }
                }
            }
        }
    }
    override fun onResume() { super.onResume(); model.resume() }
}

@Composable
private fun Home(s: Screen,m: RelayModel) {
    var dialog by rememberSaveable { mutableStateOf("") }
    var web by rememberSaveable { mutableStateOf(false) }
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
    val globalAllowed = s.permitted && s.rules.excluded.isEmpty()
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
            dialog = "settings"
        }
    }
    LaunchedEffect(waitingNotifPerm, s.running, s.paused, s.active, globalAllowed, s.vpnSupported, s.vpnPrepared, s.rules.system, s.busy) {
        if(!waitingNotifPerm && !autoAskedVpn && s.hasProxy && s.running && !s.paused && !s.busy && s.rules.system && !s.active && !globalAllowed && s.vpnSupported && !s.vpnPrepared) {
            autoAskedVpn = true
            ensureSystemProxy()
        }
    }
    val edit={ m.notice("");dialog="edit" }
    var initialTab by rememberSaveable { mutableIntStateOf(0) }
    val settings={ initialTab=0;m.notice("");dialog="settings" }
    val close={ m.notice("");dialog="" }
    val list=rememberLazyListState()
    LaunchedEffect(web) { list.scrollToItem(0) }
    val motion=LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val moving=motion.value.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) && dialog.isEmpty()
    fun launch(item: Service?,website: Boolean) {
        val url = address.takeIf { item==null }.orEmpty()
        if(!s.hasProxy && (website || s.installed.containsKey(item?.pkg))) edit()
        else if(website && s.running && !s.paused && !s.active) {
            if(s.rules.system && (globalAllowed || s.vpnSupported)) ensureSystemProxy { m.open(item,true,url) }
            else {
                m.notice(s.t("Включите «Прокси Android» в настройках.","Enable Android proxy in Settings."))
                settings()
            }
        }
        else m.open(item,website,url)
    }
    BackHandler(web && dialog.isEmpty()) { web=false }
    BackHandler(dialog=="settings" || dialog=="help") { if(!s.busy)close() }
    val page=when(dialog) { "settings","help" -> dialog; else -> "home" }
    AnimatedContent(page,modifier=Modifier.fillMaxSize().background(p.bg),transitionSpec={
        val forward=targetState!="home"
        val enter=slideInHorizontally(tween(325,easing=FastOutSlowInEasing)) { if(forward)it else -it/4 }+fadeIn(tween(180))
        val exit=slideOutHorizontally(tween(305,easing=FastOutSlowInEasing)) { if(forward)-it/4 else it }+fadeOut(tween(225))
        enter togetherWith exit
    },label="page") { destination ->
    when(destination) {
        "settings" -> Settings(s,m,close,{ ensureSystemProxy() },initialTab)
        "help" -> Help(s,close)
        else -> Column(Modifier.fillMaxSize().background(p.bg).safeDrawingPadding().imePadding().padding(horizontal=15.dp)) {
        Row(Modifier.fillMaxWidth().height(61.dp).padding(start=6.dp),verticalAlignment=Alignment.CenterVertically) {
            Image(painterResource(R.drawable.relay),null,Modifier.size(30.dp))
            Text("Relay",Modifier.weight(1f).padding(start=10.dp),fontWeight=FontWeight.Bold,
                fontSize=22.sp,letterSpacing=(-.5).sp)

            IconButton(onClick={dialog="help"}) { Glyph(R.drawable.ic_help,s.t("Справка","Help")) }
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f),state=list,contentPadding=PaddingValues(bottom=12.dp)) {
            item("status") {
                Connection(s,m,edit,moving) {initialTab=1;m.notice("");dialog="settings"}
                if(s.hasProxy && s.running && s.rules.system && !s.active && !s.busy) {
                    val prompt = when {
                        !globalAllowed && s.vpnSupported -> s.t("Разрешите «Прокси Android» в 1 нажатие ›","Allow Android proxy in 1 tap ›")
                        !globalAllowed -> s.t("Прокси Android требует разрешения ADB ›","Android proxy needs ADB permission ›")
                        else -> s.t("Прокси Android не применён ›","Android proxy not applied ›")
                    }
                    val bannerColor = if(!globalAllowed && s.vpnSupported) p.accent else MaterialTheme.colorScheme.error
                    Text(prompt,
                        Modifier.clickable {
                            if(globalAllowed || s.vpnSupported) ensureSystemProxy()
                            else settings()
                        }.padding(10.dp),color=bannerColor,fontSize=14.sp,fontWeight=FontWeight.Medium)
                }
                if(s.error.isNotBlank()) Text(s.error,Modifier.padding(9.dp),color=MaterialTheme.colorScheme.error,fontSize=14.sp)
            }
            item("tabs") {
                Row(Modifier.fillMaxWidth().padding(top=20.dp,bottom=12.dp),verticalAlignment=Alignment.CenterVertically) {
                            Text(if(web)s.t("Сайты","Web") else s.t("Приложения","Apps"),
                                Modifier.weight(1f),fontSize=28.sp,letterSpacing=(-.9).sp,fontWeight=FontWeight.Bold)
                            Text(services.size.toString(),color=p.muted,fontSize=14.sp,fontWeight=FontWeight.SemiBold)
                        }
                    AnimatedVisibility(web,enter=expandVertically(tween(235))+fadeIn(),exit=shrinkVertically(tween(190))+fadeOut()) {
                OutlinedTextField(address,{address=it},Modifier.fillMaxWidth().padding(top=10.dp),singleLine=true,
                    placeholder={ Text("https://example.org") },shape=RoundedCornerShape(14.dp),
                    keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Uri,imeAction=ImeAction.Go),
                    keyboardActions=KeyboardActions(onGo={launch(null,true)}),
                    trailingIcon={ IconButton(onClick={launch(null,true)}) { Glyph(R.drawable.ic_arrow,s.t("Открыть","Open")) } })
                }
                if(web) Spacer(Modifier.height(12.dp))
                }
                items(services.chunked(2),key={ it.first().pkg }) { pair ->
                    Row(Modifier.fillMaxWidth().padding(bottom=10.dp),horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                        pair.forEach { item ->
                            val installed=s.installed.containsKey(item.pkg)
                            val open=installed || web
                            val mono=item.title in listOf("ChatGPT","Grok","X")
                            val action=if(open)s.t("Открыть","Open") else s.t("Установить","Install")
                            Column(Modifier.weight(1f).clip(RoundedCornerShape(19.dp)).background(p.surface)
                                .clickable(onClickLabel=action) { launch(item,web) }.padding(15.dp)) {
                                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                                    Image(painterResource(item.icon),null,Modifier.size(30.dp),
                                        colorFilter=if(mono) ColorFilter.tint(p.ink) else null)
                                    Spacer(Modifier.weight(1f))
                                    Glyph(if(open)R.drawable.ic_arrow else R.drawable.ic_plus,null,17,p.muted)
                                }
                                Text(item.title,Modifier.padding(top=10.dp),fontWeight=FontWeight.SemiBold,
                                    fontSize=17.sp,letterSpacing=(-.3).sp,maxLines=1,overflow=TextOverflow.Ellipsis)
                                Text(if(web)item.url else action,color=if(open)p.muted else p.accent,
                                    fontSize=13.sp,lineHeight=18.sp,maxLines=1,overflow=TextOverflow.Ellipsis)
                            }
                        }
                        if(pair.size==1) Spacer(Modifier.weight(1f))
                    }
                }
            }
            HorizontalDivider(color=p.border)
            Row(Modifier.fillMaxWidth().padding(vertical=6.dp)) {
                val icons=listOf(R.drawable.ic_grid,R.drawable.ic_globe,R.drawable.ic_route,R.drawable.ic_prefs)
                val labels=listOf(s.t("Приложения","Apps"),s.t("Сайты","Web"),s.t("Правила","Routing"),s.t("Настройки","Settings"))
                labels.forEachIndexed { index,label ->
                    val selected=index==if(web)1 else 0
                    val tint=if(selected)p.accent else p.muted
                    Column(Modifier.weight(1f).clip(RoundedCornerShape(15.dp))
                        .background(if(selected)p.accent.copy(.1f) else Color.Transparent)
                        .selectable(selected,role=androidx.compose.ui.semantics.Role.Tab) {
                            if(index<2) web=index==1 else {
                                initialTab=if(index==2)1 else 0
                                m.notice("")
                                dialog="settings"
                            }
                        }.padding(vertical=9.dp),horizontalAlignment=Alignment.CenterHorizontally) {
                        Glyph(icons[index],null,21,tint)
                        Text(label,Modifier.padding(top=4.dp),fontWeight=FontWeight.SemiBold,color=tint,
                            fontSize=12.sp,lineHeight=15.sp,maxLines=1,overflow=TextOverflow.Ellipsis)
                    }
                }
            }
        }
        }
    }
    if(dialog=="edit") {
        Editor(s,m,close) {
            close()
            autoAskedVpn = false
            if(Build.VERSION.SDK_INT>=33 && ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)!=android.content.pm.PackageManager.PERMISSION_GRANTED) {
                waitingNotifPerm = true
                notifications.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}

@Composable
private fun Connection(s: Screen,m: RelayModel,edit: ()->Unit,moving: Boolean,routing: ()->Unit) {
    val p=Colors.current
    val live=s.running && s.details.isNotBlank() && !s.paused
    val shape=RoundedCornerShape(21.dp)
    val color=if(live)p.accent else p.muted
    Column(Modifier.fillMaxWidth().clip(shape)
        .background(Brush.horizontalGradient(listOf(p.panel,p.panelEnd)))) {
        Box(Modifier.fillMaxWidth()) {
            Art(live,s.busy,moving,s.light,Modifier.matchParentSize().alpha(if(live) .96f else .72f))
            Column(Modifier.fillMaxWidth(.66f).padding(start=18.dp,top=17.dp,bottom=12.dp)) {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Box(Modifier.size(17.dp).background(color.copy(.14f),CircleShape),contentAlignment=Alignment.Center) {
                        if(s.busy) CircularProgressIndicator(Modifier.size(13.dp),strokeWidth=2.dp,color=p.accent)
                        else Box(Modifier.size(8.dp).background(color,CircleShape))
                    }
                    val status=when {
                        s.busy -> s.progress.ifBlank { s.t("Проверяем…","Checking…") }
                        s.paused || !s.hasProxy -> s.t("Нет подключения","Disconnected")
                        !live -> s.t("Не проверен","Unverified")
                        s.active -> s.t("Прокси Android","Android proxy")
                        else -> s.t("Локальный прокси","Local proxy")
                    }
                    Text(status,Modifier.padding(start=6.dp).fillMaxWidth(),fontSize=13.sp,fontWeight=FontWeight.Bold,
                        maxLines=1,overflow=TextOverflow.Ellipsis,color=color)
                }
                Row(Modifier.fillMaxWidth().padding(top=4.dp).heightIn(min=41.dp)
                    .clip(RoundedCornerShape(9.dp)).clickable(enabled=s.ready&&!s.busy,onClick=edit),
                    verticalAlignment=Alignment.CenterVertically) {
                    Text(s.name.ifBlank { s.address.ifBlank { s.t("Прокси не настроен","No proxy yet") } },
                        Modifier.weight(1f,fill=false),fontSize=if(s.hasProxy)25.sp else 21.sp,
                        letterSpacing=(-.45).sp,fontWeight=FontWeight.Bold,maxLines=1,overflow=TextOverflow.Ellipsis)
                    if(s.hasProxy) {
                        Spacer(Modifier.width(7.dp))
                        Glyph(R.drawable.ic_edit,s.t("Изменить","Edit"),16,p.ink.copy(.76f))
                    }
                }
                val details=if(s.name.isNotEmpty() || s.address.substringBefore(':')==s.details.substringBefore(" · ")) s.details.substringAfter(" · ") else s.details
                Text(if(s.hasProxy) s.scheme.uppercase()+" · "+details.ifBlank { s.t("Сохранён","Saved") }
                     else s.t("HTTP, HTTPS или SOCKS5","HTTP, HTTPS or SOCKS5"),Modifier.fillMaxWidth(),
                     fontSize=12.sp,lineHeight=16.sp,maxLines=2,color=p.ink.copy(.8f),overflow=TextOverflow.Ellipsis)
            }
        }
        Row(Modifier.fillMaxWidth().padding(start=14.dp,end=14.dp,bottom=12.dp),horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically) {
            if(!s.hasProxy) Action(s.t("Добавить прокси","Add proxy"),edit,Modifier.fillMaxWidth(),primary=true,symbol=R.drawable.ic_plus,enabled=s.ready&&!s.busy)
            else {
                Action(if(s.paused)s.t("Подключиться","Connect") else s.t("Отключиться","Disconnect"),
                    m::toggle,Modifier.weight(1f),primary=s.paused,enabled=!s.busy,compact=true)
                if(!s.paused) Action(s.t("Проверить","Check"),m::check,Modifier.size(40.dp),symbol=R.drawable.ic_refresh,compact=true,enabled=!s.busy)
            }
        }
        HorizontalDivider(Modifier.padding(horizontal=16.dp),color=p.border)
        Row(Modifier.fillMaxWidth().clickable(onClick=routing).padding(horizontal=17.dp)
            .heightIn(min=48.dp),verticalAlignment=Alignment.CenterVertically) {
            Glyph(R.drawable.ic_route,null,17,p.accent)
            Text(s.t("Правила","Routing"),Modifier.weight(1f).padding(horizontal=10.dp),fontWeight=FontWeight.SemiBold,fontSize=14.sp)
            Text("›",color=p.muted,fontSize=21.sp)
        }
    }
}
