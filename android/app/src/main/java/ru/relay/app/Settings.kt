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
    var raw by remember { mutableStateOf("") }
    var tab by rememberSaveable { mutableIntStateOf(initialTab) }
    var compact by rememberSaveable { mutableStateOf(true) }
    var expand by remember { mutableStateOf(r.direct.isNotBlank() || r.force.isNotBlank()) }
    val file=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri!=null)m.read(uri) { raw=it }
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
                            if(r.system && !s.permitted && s.vpnSupported) {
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
                        Heading(s.t("Маршрутизация","Routing mode"))
                        Group {
                            for(i in 0..2) {
                                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(13.dp))
                            .background(if(r.mode==i)p.accent.copy(.105f) else Color.Transparent)
                            .selectable(selected=r.mode==i,role=Role.RadioButton) {r=r.copy(mode=i)}
                            .padding(horizontal=12.dp,vertical=12.dp),
                                    verticalAlignment=Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(s.modeTitle(i),fontWeight=FontWeight.SemiBold,fontSize=15.sp)
                                        Note(when(i) {
                                            0 -> s.t("Правила ниже имеют приоритет","Rules below take priority")
                                            1 -> s.t("ИИ, видео и социальные сети","AI, video and social media")
                                            else -> s.t("Импорт списков и исключений","Import lists and exclusions")
                                        })
                                    }
                                    RadioButton(r.mode==i,null)
                                }

                            }
                            if(r.mode==2) {
                                Toggle(s.t("ИИ и соцсети в приоритете","Prioritize AI and social sites"),r.priority) {r=r.copy(priority=it)}
                                if(r.profile.isNotEmpty())Note(r.profile)
                                OutlinedTextField(if(raw.length>4096)s.t("Файл загружен","File loaded") else raw,{raw=it},
                                    Modifier.fillMaxWidth(),label={Text("HAPP / JSON")},maxLines=3)
                                Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                    Action("RoscomVPN",{raw="RoscomVPN"},Modifier.weight(1f),compact=true)
                                    Action(s.t("Из файла","Import file"),{file.launch(arrayOf("*/*"))},Modifier.weight(1f),compact=true)
                                }
                            }
                        }
                        Group {
                            Toggle(s.t("Российские сайты напрямую","Bypass Russian sites"),r.bypass) {r=r.copy(bypass=it)}
                            Row(Modifier.fillMaxWidth().clickable {expand=!expand}.padding(vertical=6.dp)) {
                                Text(s.t("Свои домены","Custom domains"),Modifier.weight(1f),color=p.accent)
                                Text(if(expand)"−" else "+",color=p.accent)
                            }
                            if(expand) {
                                OutlinedTextField(r.force,{r=r.copy(force=it)},Modifier.fillMaxWidth(),label={Text(s.t("Через прокси","Proxy"))},maxLines=4)
                                OutlinedTextField(r.direct,{r=r.copy(direct=it)},Modifier.fillMaxWidth(),label={Text(s.t("Напрямую","Direct"))},maxLines=4)
                                Note(s.t("Домены через запятую","Comma-separated domains"))
                            }
                        }
                    }
                    else -> {
                        Heading(s.t("Тема","Theme"))
                        Row(horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                            for(day in listOf(false,true)) {
                                val selected=day==s.light
                                Column(Modifier.weight(1f).clip(RoundedCornerShape(18.dp)).background(p.surface)
                                    .border(1.dp,if(selected)p.accent else p.border,RoundedCornerShape(18.dp))
                                    .clickable {m.appearance(light=day)}.padding(12.dp)) {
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
                                        if(selected)Glyph(R.drawable.ic_check,null,17,p.accent)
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
                                Box(Modifier.size(40.dp).border(2.dp,if(chosen)tint else Color.Transparent,CircleShape)
                                    .padding(5.dp).background(tint,CircleShape),contentAlignment=Alignment.Center) {
                                    if(chosen) Glyph(R.drawable.ic_check,null,17,MaterialTheme.colorScheme.onPrimary)
                                }
                            }
                        }
                    }
                }
                Heading(s.t("Язык","Language"))
                        Group { Segments(listOf("English","Русский"),if(s.ru)1 else 0) {m.appearance(ru=it==1)} }
                        Text("Relay 1.2.0",Modifier.align(Alignment.CenterHorizontally),color=p.muted,fontSize=12.sp)
                    }
                }
            }
        }
        if(s.error.isNotBlank()) Text(s.error,color=MaterialTheme.colorScheme.error,fontSize=13.sp)
        if(s.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if(s.progress.isNotBlank())Note(s.progress)
        AnimatedVisibility(r!=s.rules || raw.isNotBlank()) {
            Action(s.t("Применить изменения","Apply changes"),{m.apply(r,raw,close)},
                Modifier.fillMaxWidth().padding(vertical=12.dp).height(48.dp),primary=true,enabled=!s.busy)
        }
    }
}
