package ru.relay.app

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import ru.relay.design.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics

@Composable
private fun Group(body: @Composable ColumnScope.()->Unit) {
    Column(Modifier.fillMaxWidth().background(Colors.current.surface,RoundedCornerShape(20.dp)).padding(16.dp),
        verticalArrangement=Arrangement.spacedBy(12.dp),content=body)
}

@Composable
private fun Heading(label: String) {
    Text(label,Modifier.padding(start=5.dp,top=4.dp),fontSize=17.sp,fontWeight=FontWeight.SemiBold,color=Colors.current.ink)
}

@Composable
private fun Feature(icon: Int,title: String,summary: String,on: Boolean,change:(Boolean)->Unit) {
    val p=Colors.current
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { change(!on) },
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(38.dp).background(p.action,CircleShape),contentAlignment=Alignment.Center) {
            if(icon==R.drawable.logo_telegram) Image(painterResource(icon),null,Modifier.size(25.dp))
            else Glyph(icon,null,21,p.accent)
        }
        Column(Modifier.weight(1f)) {
            Text(title,fontSize=15.sp,fontWeight=FontWeight.SemiBold)
            Note(summary)
        }
        Switch(on,change)
    }
}

@Composable
fun Settings(s: Screen,m: RelayModel,close: ()->Unit,requestVpn: ()->Unit = {},initialTab: Int = 0) {
    val p=Colors.current
    var r by remember { mutableStateOf(s.rules) }
    var tab by rememberSaveable { mutableIntStateOf(initialTab) }
    var compact by rememberSaveable { mutableStateOf(true) }
    var showApps by remember { mutableStateOf(false) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == android.app.Activity.RESULT_OK) m.apply(r,close)
        else m.notice(s.t("Для исключений разрешите локальный профиль Android.","Allow the local Android profile for app exclusions."))
    }
    if(showApps) AppExclusions(s,r.excluded,{showApps=false}) { selected ->
        r=r.copy(excluded=selected)
        showApps=false
    }
    Column(Modifier.fillMaxSize().background(p.bg).safeDrawingPadding().imePadding().padding(horizontal=14.dp)) {
        Row(Modifier.fillMaxWidth().height(62.dp),verticalAlignment=Alignment.CenterVertically) {
            val back={ if(tab==2)tab=0 else close() }
            androidx.activity.compose.BackHandler(tab==2) { if(!s.busy)tab=0 }
            IconButton(onClick=back,enabled=!s.busy,modifier=Modifier.size(40.dp).background(p.surface,CircleShape).rotate(225f)) {
                Glyph(R.drawable.ic_arrow,s.t("Назад","Back"),21,p.ink)
            }
            Text(when(tab) {
                1 -> s.t("Правила","Routing")
                2 -> s.t("Оформление","Appearance")
                else -> s.t("Настройки","Settings")
            },Modifier.padding(start=14.dp),fontSize=29.sp,fontWeight=FontWeight.Bold,letterSpacing=(-.9).sp)
        }
        AnimatedContent(tab,Modifier.weight(1f).fillMaxWidth(),transitionSpec={
            val d=if(targetState>initialState)1 else -1
            (slideInHorizontally(tween(265)){it*d/3}+fadeIn(tween(220))) togetherWith
                (slideOutHorizontally(tween(220)){-it*d/3}+fadeOut(tween(160)))
        },label="preferences") { section ->
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical=16.dp),
                verticalArrangement=Arrangement.spacedBy(12.dp)) {
                when(section) {
                    0 -> {
                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(p.surface)
                            .clickable {tab=2}.padding(horizontal=17.dp,vertical=18.dp),verticalAlignment=Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(s.t("Оформление","Appearance"),fontSize=18.sp,fontWeight=FontWeight.SemiBold)
                                Note(s.t("Тема, цвет и язык","Theme, accent and language"))
                            }
                            relayAccents.take(3).forEach {
                                Box(Modifier.size(22.dp).background(it.color(s.light),CircleShape).border(2.dp,p.surface,CircleShape))
                            }
                            Text("›",Modifier.padding(start=10.dp),color=p.muted,fontSize=24.sp)
                        }
                        if(s.hasProxy) {
                            Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp))
                                .background(Brush.linearGradient(listOf(p.panelEnd,p.panel)))) {
                                Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(13.dp)) {
                                    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                                        Image(painterResource(R.drawable.relay),null,Modifier.size(42.dp))
                                        Column(Modifier.weight(1f)) {
                                            Text(s.name.ifBlank {s.address},fontSize=20.sp,fontWeight=FontWeight.Bold,maxLines=1,overflow=TextOverflow.Ellipsis)
                                            SelectionContainer { Note(s.scheme.uppercase()+" · "+s.address) }
                                        }
                                        Box(Modifier.size(10.dp).background(if(s.active)p.accent else p.muted,CircleShape))
                                    }
                                    HorizontalDivider(color=p.muted.copy(.18f))
                                    Row(verticalAlignment=Alignment.CenterVertically) {
                                        Text(s.t("Формат ссылки","Link format"),Modifier.weight(1f),fontSize=14.sp,fontWeight=FontWeight.Medium)
                                        Box(Modifier.width(137.dp)) {
                                            Segments(listOf("Relay","URL"),if(compact)0 else 1){ compact=it==0 }
                                        }
                                    }
                                    Row(horizontalArrangement=Arrangement.spacedBy(9.dp)) {
                                        Action(s.t("Копировать","Copy link"),{m.share(compact,true)},Modifier.weight(1f),primary=true)
                                        Action(s.t("Поделиться","Share"),{m.share(compact,false)},Modifier.weight(1f))
                                    }
                                    Note(if(compact)s.t("Для новой Relay. В ссылке есть пароль.","For the new Relay. Includes a password.")
                                        else s.t("Для старых версий. В ссылке есть пароль.","For older versions. Includes a password."))
                                }
                            }
                        }
                        Heading(s.t("Подключения","Connections"))
                        Group {
                            Feature(R.drawable.ic_globe,s.t("Прокси Android","Android proxy"),
                                s.t("Браузер и совместимые приложения","Browser and supported apps"),r.system) {r=r.copy(system=it)}
                            if(r.system && r.excluded.isNotEmpty()) {
                Note(s.t("Исключения используют локальный профиль Android.","Exclusions use the local Android profile."))
            } else if(r.system && !s.permitted && s.vpnSupported) {
                                Note(s.t("Локальный профиль Android работает без туннеля. Значок VPN можно скрыть, выдав разрешение через ADB.",
                                    "Works without PC or ADB via Android's local proxy profile (no tunneling). Grant ADB permission once if you prefer hiding the VPN icon."))
                                if(!s.vpnPrepared && s.running) {
                                    Action(s.t("Разрешить прокси Android","Allow Android proxy"),requestVpn,Modifier.fillMaxWidth(),primary=true,compact=true)
                                }
                            } else if(r.system && !s.permitted) SelectionContainer {
                                Note(s.t("Разрешите через ADB","Grant permission via ADB")+"\nadb shell pm grant ru.relay.app android.permission.WRITE_SECURE_SETTINGS")
                            }
                            if(r.system && s.rules.system && s.running && s.permitted && !s.active)
                                Note(s.t("Проверьте, не задан ли другой прокси.","Check for another proxy in network settings."))
                            HorizontalDivider(color=p.border)
                            Feature(R.drawable.logo_telegram,"Telegram",s.t("Передавать SOCKS5 при открытии","Offer SOCKS5 on launch"),r.telegram) {r=r.copy(telegram=it)}
                        }
                        if(s.port>0) SelectionContainer { Note(s.t("Локальный адрес","Local address")+"  ·  127.0.0.1:${s.port}") }
                    }
                    1 -> {
                        Heading(s.t("Без прокси","Direct connections"))
                        Group {
                            for (label in listOf(s.t("Российские сайты","Russian sites"),s.t("Игры и лаунчеры","Games and launchers"))) {
                                Row(verticalAlignment=Alignment.CenterVertically) {
                                    Glyph(R.drawable.ic_check,null,19,p.accent)
                                    Text(label,Modifier.padding(start=12.dp),fontWeight=FontWeight.Medium)
                                }
                            }
                            HorizontalDivider(color=p.border)
                            Note(s.t("Остальные сайты открываются через прокси.","Other sites use the proxy."))
                        }
                        if(s.vpnSupported) {
                            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(p.surface)
                                .clickable { showApps=true }.padding(17.dp),verticalAlignment=Alignment.CenterVertically) {
                                Text(s.t("Исключения приложений","App exclusions"),Modifier.weight(1f),fontWeight=FontWeight.SemiBold)
                                Text(r.excluded.size.toString(),color=p.accent)
                                Text("›",Modifier.padding(start=12.dp),color=p.muted,fontSize=22.sp)
                            }
                            Note(s.t("Игры и приложения бесконтактной оплаты добавляются автоматически. Выбор можно изменить.",
                                "Games and contactless payment apps are added automatically. You can change the selection."))
                            if(r.excluded.isNotEmpty()) Note(if(r.system)
                                s.t("Для исключений Android покажет значок VPN. Трафик не туннелируется.",
                                    "Android shows a VPN icon for exclusions. Traffic is not tunneled.")
                                else s.t("Чтобы применить исключения, включите прокси Android.","Enable Android proxy to use exclusions."))
                        } else Note(s.t("Исключения приложений доступны с Android 10.","App exclusions require Android 10 or later."))
                        Heading(s.t("Свои исключения","Custom exclusions"))
                        OutlinedTextField(r.direct,{r=r.copy(direct=it)},Modifier.fillMaxWidth(),
                            shape=RoundedCornerShape(16.dp),placeholder={Text("example.com, site.org")},minLines=2,maxLines=5)
                        Note(s.t("Домены через запятую. Поддомены включены.","Separate domains with commas. Includes subdomains."))
                    }
                    else -> {
                        Heading(s.t("Тема","Theme"))
                        Row(horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                            for(day in listOf(false,true)) {
                                val selected=day==s.light
                                Column(Modifier.weight(1f).clip(RoundedCornerShape(18.dp))
                                    .background(if(selected)p.accent.copy(.10f) else p.surface)
                                    .border(if(selected)2.dp else 1.dp,if(selected)p.accent else p.border,RoundedCornerShape(18.dp))
                                    .selectable(selected,role=Role.RadioButton){m.appearance(light=day)}.padding(12.dp)) {
                                    RelayTheme(day,s.accent) {
                                        val c=Colors.current
                                        Column(Modifier.fillMaxWidth().background(c.bg,RoundedCornerShape(12.dp)).padding(10.dp),
                                            verticalArrangement=Arrangement.spacedBy(6.dp)) {
                                            Image(painterResource(R.drawable.relay),null,Modifier.size(17.dp))
                                            Box(Modifier.fillMaxWidth().height(46.dp).background(c.panelEnd,RoundedCornerShape(9.dp))) {
                                                Art(true,false,false,day,Modifier.matchParentSize())
                                                Box(Modifier.padding(7.dp).align(Alignment.BottomStart).width(28.dp).height(9.dp)
                                                    .background(c.accent,CircleShape))
                                            }
                                            repeat(2){ Box(Modifier.fillMaxWidth().height(14.dp).background(c.action,CircleShape)) }
                                        }
                                    }
                                    Row(Modifier.padding(top=10.dp),verticalAlignment=Alignment.CenterVertically) {
                                        Text(if(day)s.t("Светлая","Light") else s.t("Тёмная","Dark"),Modifier.weight(1f),fontSize=14.sp)
                                        if(selected) SelectionDot(p.accent, MaterialTheme.colorScheme.onPrimary, false)
                                    }
                                }
                            }
                        }
                        Group {
                    val current=relayAccents[s.accent]
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                        Text(s.t("Цвет акцента","Accent color"),Modifier.weight(1f),fontWeight=FontWeight.SemiBold)
                        Text(s.t(current.ru,current.en),color=p.accent,fontSize=14.sp)
                    }
                    Row(Modifier.fillMaxWidth()) {
                        relayAccents.forEachIndexed { index,choice ->
                            val chosen=index==s.accent
                            val tint=choice.color(s.light)
                            val label=s.t(choice.ru,choice.en)
                            Box(Modifier.weight(1f).height(48.dp).clip(CircleShape)
                                .semantics {contentDescription=label}
                                .selectable(selected=chosen,role=Role.RadioButton) {m.appearance(accent=index)},
                                contentAlignment=Alignment.Center) {
                                SelectionDot(tint,if(chosen)MaterialTheme.colorScheme.onPrimary else null,true)
                            }
                        }
                    }
                }
                Heading(s.t("Язык","Language"))
                        Group { Segments(listOf("English","Русский"),if(s.ru)1 else 0) {m.appearance(ru=it==1)} }
                        Text("Relay 1.2.1",Modifier.align(Alignment.CenterHorizontally),color=p.muted,fontSize=12.sp)
                    }
                }
            }
        }
        if(s.error.isNotBlank()) Text(s.error,color=MaterialTheme.colorScheme.error,fontSize=13.sp)
        if(s.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if(s.progress.isNotBlank())Note(s.progress)
        AnimatedVisibility(r!=s.rules) {
            Action(s.t("Применить изменения","Apply changes"),{
                val intent = if(r.system && r.excluded.isNotEmpty()) ProxyVpnService.prepareIntent(context) else null
                if(intent!=null) consent.launch(intent) else m.apply(r,close)
            },
                Modifier.fillMaxWidth().padding(vertical=12.dp).height(48.dp),primary=true,enabled=!s.busy)
        }
    }
}

@Composable
private fun SelectionDot(tint:Color, ink:Color?, ring:Boolean) {
    Canvas(Modifier.size(if(ring)40.dp else 20.dp)) {
        val d=size.minDimension
        if(ink!=null && ring)drawCircle(tint,d*.475f,style=androidx.compose.ui.graphics.drawscope.Stroke(d*.05f))
        val r=if(ring)d*.375f else d*.5f
        drawCircle(tint,r)
        if(ink!=null) {
            val check=Path().apply {
                moveTo(center.x-r*.45f,center.y)
                lineTo(center.x-r*.13f,center.y+r*.32f)
                lineTo(center.x+r*.45f,center.y-r*.32f)
            }
            drawPath(check,ink,style=androidx.compose.ui.graphics.drawscope.Stroke(r*.16f,cap=StrokeCap.Round,join=StrokeJoin.Round))
        }
    }
}
