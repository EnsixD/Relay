package ru.relay.app

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import ru.relay.design.*

@Composable
internal fun SettingGroup(content: @Composable ColumnScope.()->Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Colors.current.surface),
        content=content)
}

@Composable
internal fun SettingTitle(text: String, detail: String="") {
    Row(Modifier.fillMaxWidth().padding(start=4.dp,end=4.dp,top=6.dp),verticalAlignment=Alignment.CenterVertically) {
        Text(text,Modifier.weight(1f),fontSize=16.sp,lineHeight=20.sp,fontWeight=FontWeight.SemiBold)
        if(detail.isNotBlank()) Text(detail,fontSize=13.sp,color=Colors.current.accent)
    }
}

@Composable
internal fun SettingRow(icon: Int,title: String,summary: String="",modifier: Modifier=Modifier,
                        trailing: @Composable ()->Unit={}) {
    val p=Colors.current
    Row(modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=15.dp),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        if(icon==R.drawable.logo_telegram) Image(painterResource(icon),null,Modifier.size(24.dp))
        else Glyph(icon,null,22,p.accent)
        Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(3.dp)) {
            Text(title,fontSize=16.sp,lineHeight=20.sp,fontWeight=FontWeight.SemiBold)
            if(summary.isNotBlank()) Note(summary)
        }
        trailing()
    }
}

@Composable
internal fun RowDivider() {
    HorizontalDivider(Modifier.padding(start=50.dp),thickness=.65.dp,color=Colors.current.border)
}

@Composable
private fun ChoiceRow(icon: Int,title: String,detail: String,checked: Boolean,enabled: Boolean,
                      change: (Boolean)->Unit) {
    SettingRow(icon,title,detail,Modifier.toggleable(checked,enabled=enabled,role=Role.Switch,onValueChange=change)) {
        Switch(checked,null,enabled=enabled)
    }
}

@Composable
internal fun Settings(s: Screen,m: RelayModel,close: ()->Unit,requestVpn: ()->Unit,tab: Int) {
    val ctx=LocalContext.current
    var system by rememberSaveable { mutableStateOf(s.rules.system) }
    var telegram by rememberSaveable { mutableStateOf(s.rules.telegram) }
    var direct by rememberSaveable { mutableStateOf(s.rules.direct) }
    var apps by rememberSaveable { mutableStateOf(ArrayList(s.rules.excluded)) }
    var previousApps by rememberSaveable { mutableStateOf(ArrayList(s.rules.excluded)) }
    var showApps by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(s.rules.excluded,showApps) {
        if (!showApps && previousApps != s.rules.excluded) {
            apps = ArrayList(Exclusions.merge(apps,previousApps,s.rules.excluded))
            previousApps = ArrayList(s.rules.excluded)
        }
    }
    var input by rememberSaveable { mutableStateOf("") }
    val pendingSites=remember(direct,input) { if(input.isBlank())direct else mergeDomains(direct,input) }
    val draft=when(tab) {
        1 -> s.rules.copy(direct=pendingSites?:direct,excluded=apps)
        3 -> s.rules.copy(system=system,telegram=telegram)
        else -> s.rules
    }
    val consent=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if(it.resultCode==android.app.Activity.RESULT_OK) m.apply(draft,close)
        else m.notice(s.t("Для исключений разрешите локальный профиль Android.","Allow the local profile to use app exclusions."))
    }
    if (tab == 1 && s.vpnSupported) {
        LaunchedEffect(m, s.rules.excluded) { m.catalog.refresh() }
    }
    if(showApps) AppExclusions(s,m.catalog,apps,{showApps=false}) { selected ->
        apps=ArrayList(selected)
        m.notice("")
        showApps=false
    }
    fun save() {
        if(pendingSites==null) {
            m.notice(s.t("Проверьте домен. Введите его без протокола и пути.","Enter a domain without protocol or path."))
            return
        }
        val needsProfile=s.vpnSupported && (!s.permitted || draft.excluded.isNotEmpty())
        val intent=if(draft.system && needsProfile) ProxyVpnService.prepareIntent(ctx) else null
        if(intent!=null) consent.launch(intent) else m.apply(draft,close)
    }
    val title=when(tab) {
        1 -> s.t("Правила","Routing")
        2 -> s.t("Оформление","Appearance")
        else -> s.t("Подключение","Connection")
    }
    Page(s,title,close,footer={
        if(s.error.isNotBlank()) Text(s.error,Modifier.padding(horizontal=18.dp,vertical=6.dp),
            color=MaterialTheme.colorScheme.error,fontSize=13.sp)
        if(s.busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        AnimatedVisibility(draft!=s.rules || input.isNotBlank()) {
            Action(s.t("Сохранить изменения","Save changes"),::save,
                Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=10.dp).heightIn(min=48.dp),
                primary=true,enabled=!s.busy)
        }
    }) {
        when(tab) {
            1 -> RoutingSection(s,draft.copy(direct=direct),input,{input=it;m.notice("")},{direct=it;m.notice("")},{showApps=true})
            2 -> AppearanceSection(s,m)
            else -> ConnectionSection(s,draft,{system=it;m.notice("")},{telegram=it;m.notice("")},requestVpn)
        }
    }
}

@Composable
private fun ConnectionSection(s: Screen, r: Rules,setSystem:(Boolean)->Unit,setTelegram:(Boolean)->Unit,
                              requestVpn:()->Unit) {
    SettingTitle(s.t("Где использовать","Use proxy in"))
    SettingGroup {
        ChoiceRow(R.drawable.vad_globe,s.t("Прокси Android","Android proxy"),
            s.t("Браузер и совместимые приложения","Browser and supported apps"),r.system,!s.busy,setSystem)
        RowDivider()
        ChoiceRow(R.drawable.logo_telegram,"Telegram",
            s.t("Предлагать SOCKS5 при запуске","Offer SOCKS5 on launch"),r.telegram,!s.busy,setTelegram)
    }
    AnimatedVisibility(r.system) {
        Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {
            SettingTitle(s.t("Доступ Android","Android access"))
            SettingGroup {
                val needsProfile=s.vpnSupported && (!s.permitted || r.excluded.isNotEmpty())
                val text=when {
                    needsProfile && !s.vpnPrepared && !s.running ->
                        s.t("При первом подключении Android запросит разрешение для локального профиля.",
                            "Android will ask for local profile access on the first connection.")
                    needsProfile -> s.t("Локальный профиль Android задаёт прокси без общего туннелирования и отдельно проводит трафик Facebook и Messenger.",
                        "The local Android profile sets the proxy without full tunneling and routes Facebook and Messenger traffic.")
                    s.permitted -> s.t("Системный прокси разрешён через ADB.","System proxy access granted via ADB.")
                    else -> s.t("Разрешите системный прокси с компьютера через ADB.","Grant system proxy access via ADB.")
                }
                SettingRow(R.drawable.vad_cable,when {
                    s.active -> s.t("Активен","Active")
                    needsProfile && !s.vpnPrepared -> s.t("Локальный профиль","Local profile")
                    !s.permitted && !s.vpnPrepared -> s.t("Нужно разрешение","Permission required")
                    else -> s.t("Доступ разрешён","Access granted")
                },text)
                if(!s.permitted && !s.vpnSupported) SelectionContainer(Modifier.padding(16.dp)) {
                    Note("adb shell pm grant ru.relay.app android.permission.WRITE_SECURE_SETTINGS")
                }
                if(s.rules.system && s.running && !s.active && needsProfile && !s.vpnPrepared) {
                    Action(s.t("Разрешить доступ","Allow access"),requestVpn,
                        Modifier.fillMaxWidth().padding(start=14.dp,end=14.dp,bottom=14.dp),enabled=!s.busy)
                }
                if(s.rules.system && s.running && !s.active && !needsProfile && s.permitted && r.excluded.isEmpty())
                    Text(s.t("Проверьте, не задан ли другой прокси.","Check for another configured proxy."),
                        Modifier.padding(14.dp),color=Colors.current.muted,fontSize=13.sp)
            }
        }
    }
    if(s.port>0 && s.running) {
        SettingTitle(s.t("Локальный адрес","Local address"))
        SettingGroup {
            SelectionContainer { SettingRow(R.drawable.vad_server,"127.0.0.1:${s.port}") }
        }
    }
}

private fun domains(value: String)=value.split(Regex("[,\\s]+")).filter(String::isNotBlank)

private fun mergeDomains(current:String,input:String): String? {
    val list=domains(input).map { it.removePrefix("*.").trimEnd('.').lowercase() }
    if(list.isEmpty() || list.any { name ->
        name.isBlank() || runCatching {
            java.net.IDN.toASCII(name,java.net.IDN.USE_STD3_ASCII_RULES).length !in 1..253
        }.getOrDefault(true)
    }) return null
    return (domains(current)+list).distinctBy {it.lowercase()}.joinToString(", ")
}

@Composable
private fun RoutingSection(s: Screen,r: Rules,input: String,type:(String)->Unit,
                           change:(String)->Unit,chooseApps:()->Unit) {
    val p=Colors.current
    val focus=LocalFocusManager.current
    val current=remember(r.direct){domains(r.direct)}
    var showSites by rememberSaveable { mutableStateOf(false) }
    var invalid by rememberSaveable { mutableStateOf(false) }
    fun add() {
        val updated=mergeDomains(r.direct,input)
        invalid=updated==null
        if(updated!=null) {
            change(updated)
            type("")
            focus.clearFocus()
        }
    }
    SettingTitle(s.t("Общий профиль","Default profile"),"GeoIP + GeoSite")
    SettingGroup {
        SettingRow(R.drawable.vad_globe,s.t("Россия и локальная сеть","Russia and local network"),
            s.t("Напрямую по доменам и IP-адресам","Direct by domain and IP address")) {
            Glyph(R.drawable.vad_check,null,18,p.accent)
        }
        RowDivider()
        SettingRow(R.drawable.vad_layout_grid,s.t("Игры и лаунчеры","Games and launchers"),
            s.t("Напрямую по доменам","Direct by domain")) {
            Glyph(R.drawable.vad_check,null,18,p.accent)
        }
    }
    SettingTitle(s.t("Мои исключения","My exclusions"))
    SettingGroup {
        SettingRow(R.drawable.vad_route,s.t("Приложения","Apps"),
            if(s.vpnSupported)s.t("Выбрано: ","Selected: ")+r.excluded.size else s.t("Нужен Android 10","Requires Android 10"),
            Modifier.clickable(enabled=s.vpnSupported&&!s.busy,onClick=chooseApps)) {
            if(s.vpnSupported) Glyph(R.drawable.vad_chevron_right,null,17,p.muted)
        }
        RowDivider()
        SettingRow(R.drawable.vad_globe,s.t("Сайты","Websites"),
            if(current.isEmpty())s.t("Добавить домены","Add domains") else s.t("Доменов: ","Domains: ")+current.size,
            Modifier.clickable(enabled=!s.busy){
                if(showSites && input.isNotBlank()) add() else showSites=!showSites
            }) {
            val angle by androidx.compose.animation.core.animateFloatAsState(if(showSites)90f else 0f,label="sites")
            Box(Modifier.rotate(angle)) { Glyph(R.drawable.vad_chevron_right,null,17,p.muted) }
        }
        AnimatedVisibility(showSites) {
            Column(Modifier.fillMaxWidth().padding(start=14.dp,end=14.dp,bottom=12.dp),
                verticalArrangement=Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(input,{type(it);invalid=false},Modifier.fillMaxWidth(),enabled=!s.busy,
                    singleLine=true,isError=invalid,placeholder={Text("example.com")},
                    keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Uri,imeAction=ImeAction.Done),
                    keyboardActions=KeyboardActions(onDone={add()}),shape=RoundedCornerShape(14.dp),
                    trailingIcon={IconButton(onClick=::add,enabled=input.isNotBlank()&&!s.busy) {
                        Glyph(R.drawable.vad_plus,s.t("Добавить","Add"),20,p.accent)
                    }})
                if(invalid) Text(s.t("Введите домен без пути и протокола.","Enter a domain without protocol or path."),
                    color=MaterialTheme.colorScheme.error,fontSize=13.sp)
                else Note(s.t("Можно через запятую. Поддомены включены.","Separate domains with commas. Includes subdomains."))
                current.forEachIndexed { index,name ->
                    Row(Modifier.fillMaxWidth().background(p.action,RoundedCornerShape(12.dp)).padding(start=12.dp),
                        verticalAlignment=Alignment.CenterVertically) {
                        Text(name,Modifier.weight(1f),fontSize=14.sp,maxLines=2,overflow=TextOverflow.Ellipsis)
                        IconButton(onClick={change(current.filterIndexed { i,_ -> i!=index }.joinToString(", "))},enabled=!s.busy) {
                            Glyph(R.drawable.ic_close,s.t("Удалить ","Remove ")+name,16,p.muted)
                        }
                    }
                }
            }
        }
    }
    Note(s.t("Остальные сайты открываются через прокси.","Other sites use the proxy."))
    if(r.excluded.isNotEmpty()) Note(if(r.system)
        s.t("Для исключений и Facebook Android показывает значок VPN. Общий трафик не туннелируется.",
            "Android shows a VPN icon for exclusions and Facebook routing. General traffic is not tunneled.")
        else s.t("Чтобы применить исключения, включите прокси Android.","Enable Android proxy to use exclusions."))
}

@Composable
private fun AppearanceSection(s: Screen,m: RelayModel) {
    val p=Colors.current
    val accent=relayAccents[s.accent]
    SettingTitle(s.t("Тема","Theme"))
    Row(Modifier.fillMaxWidth().selectableGroup(),horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        listOf(false,true).forEach { day ->
            val selected=day==s.light
            val label=if(day)s.t("Светлая","Light") else s.t("Тёмная","Dark")
            val border by animateColorAsState(if(selected)p.accent else p.border,label="preview")
            Column(Modifier.weight(1f).clip(RoundedCornerShape(20.dp)).background(p.surface)
                .border(if(selected)1.6.dp else 1.dp,border,RoundedCornerShape(20.dp))
                .selectable(selected,role=Role.RadioButton){m.appearance(light=day)}.padding(9.dp)) {
                RelayTheme(day,s.accent) {
                    val c=Colors.current
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(13.dp)).background(c.bg)
                        .padding(vertical=10.dp,horizontal=8.dp),horizontalAlignment=Alignment.CenterHorizontally) {
                        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                            Glyph(R.drawable.relay_mark,null,12,c.accent)
                            Box(Modifier.padding(start=5.dp).size(28.dp,4.dp).background(c.ink.copy(.75f),CircleShape))
                            Spacer(Modifier.weight(1f))
                            Glyph(R.drawable.vad_refresh_cw,null,10,c.muted)
                        }
                        Box(Modifier.fillMaxWidth().height(70.dp)) { PlanetArt(Modifier.fillMaxSize(),c.accent) }
                        Box(Modifier.size(42.dp,5.dp).background(c.ink.copy(.8f),CircleShape))
                        Spacer(Modifier.height(8.dp))
                        Box(Modifier.size(54.dp,12.dp).background(c.action,RoundedCornerShape(4.dp)))
                    }
                }
                Row(Modifier.fillMaxWidth().padding(start=4.dp,end=4.dp,top=10.dp,bottom=3.dp),
                    verticalAlignment=Alignment.CenterVertically) {
                    Text(label,Modifier.weight(1f),fontSize=14.sp,fontWeight=FontWeight.SemiBold)
                    Box(Modifier.size(18.dp).border(1.dp,if(selected)p.accent else p.muted,CircleShape),
                        contentAlignment=Alignment.Center) {
                        if(selected)Box(Modifier.size(10.dp).background(p.accent,CircleShape))
                    }
                }
            }
        }
    }
    SettingTitle(s.t("Цвет акцента","Accent color"),s.t(accent.ru,accent.en))
    SettingGroup {
        Row(Modifier.fillMaxWidth().selectableGroup().padding(horizontal=6.dp,vertical=12.dp)) {
            relayAccents.forEachIndexed { index,item ->
                val color=item.color(s.light)
                val selected=s.accent==index
                val name=s.t(item.ru,item.en)
                Box(Modifier.weight(1f).height(48.dp).clip(CircleShape).semantics {contentDescription=name}
                    .selectable(selected,role=Role.RadioButton){m.appearance(accent=index)},
                    contentAlignment=Alignment.Center) {
                    Box(Modifier.size(42.dp).border(1.6.dp,if(selected)color else Color.Transparent,CircleShape),
                        contentAlignment=Alignment.Center) {
                        Box(Modifier.size(32.dp).background(color,CircleShape),contentAlignment=Alignment.Center) {
                            if(selected)Glyph(R.drawable.vad_check,null,18,MaterialTheme.colorScheme.onPrimary)
                        }
                    }
                }
            }
        }
    }
    SettingTitle(s.t("Язык приложения","App language"))
    SettingGroup {
        listOf("Русский","English").forEachIndexed { i,name ->
            val selected=s.ru==(i==0)
            if(i>0)HorizontalDivider(Modifier.padding(horizontal=16.dp),color=p.border)
            Row(Modifier.fillMaxWidth().selectable(selected,role=Role.RadioButton){m.appearance(ru=i==0)}.padding(17.dp),
                verticalAlignment=Alignment.CenterVertically) {
                Text(name,Modifier.weight(1f),fontSize=16.sp,color=if(selected)p.accent else p.ink)
                if(selected) Glyph(R.drawable.vad_check,null,20,p.accent)
            }
        }
    }
}
