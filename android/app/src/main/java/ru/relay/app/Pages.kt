package ru.relay.app

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import ru.relay.design.*

@Composable
internal fun Page(s: Screen, title: String, close: ()->Unit, footer: @Composable ()->Unit = {}, body: @Composable ColumnScope.()->Unit) {
    val p=Colors.current
    Column(Modifier.fillMaxSize().background(p.bg).safeDrawingPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal=6.dp).height(62.dp), verticalAlignment=Alignment.CenterVertically) {
            IconButton(onClick=close,enabled=!s.busy,modifier=Modifier) {
                Glyph(R.drawable.vad_arrow_left,s.t("Назад","Back"),23,p.ink)
            }
            Text(title,Modifier.padding(start=5.dp),fontWeight=FontWeight.Bold,fontSize=22.sp,letterSpacing=(-.45).sp)
        }
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(horizontal=14.dp),
            verticalArrangement=Arrangement.spacedBy(14.dp)) {
            body()
            Spacer(Modifier.height(6.dp))
        }
        footer()
    }
}

@Composable
internal fun Note(text: String) {
    Text(text,fontSize=13.sp,lineHeight=18.sp,color=Colors.current.muted)
}

@Composable
internal fun Segments(options: List<String>,selected: Int,choose: (Int)->Unit) {
    val p=Colors.current
    Row(Modifier.fillMaxWidth().background(p.bg,RoundedCornerShape(14.dp)).padding(4.dp),
        horizontalArrangement=Arrangement.spacedBy(4.dp)) {
        options.forEachIndexed { index,option ->
            val fill by animateColorAsState(if(selected==index)p.action else p.bg,label="selection")
            Box(Modifier.weight(1f).heightIn(min=37.dp).clip(RoundedCornerShape(11.dp)).background(fill)
                .clickable { choose(index) }.padding(5.dp),contentAlignment=Alignment.Center) {
                Text(option,fontSize=14.sp,color=if(selected==index)p.ink else p.muted,fontWeight=FontWeight.SemiBold)
            }
        }
    }
}

@Composable
fun Help(s: Screen,close: ()->Unit) {
    var open by androidx.compose.runtime.saveable.rememberSaveable { mutableIntStateOf(-1) }
    val p=Colors.current
    @Composable fun Answer(index: Int,icon: Int,title: String,body: @Composable ColumnScope.()->Unit) {
        val active=index==open
        val angle by androidx.compose.animation.core.animateFloatAsState(if(active)90f else 0f,label="answer")
        SettingGroup {
            SettingRow(icon,title,modifier=Modifier.clickable { open=if(active)-1 else index }) {
                Box(Modifier.rotate(angle)) { Glyph(R.drawable.vad_chevron_right,null,17,p.muted) }
            }
            AnimatedVisibility(active) {
                Column(Modifier.padding(start=16.dp,end=16.dp,bottom=16.dp),
                    verticalArrangement=Arrangement.spacedBy(8.dp),content=body)
            }
        }
    }
    Page(s,s.t("Справка","Help"),close) {
        Answer(0,R.drawable.vad_plus,s.t("Как добавить прокси?","How do I add a proxy?")) {
            Note(s.t("На главной нажмите «Из буфера обмена» или «Ввести вручную». Укажите адрес и порт, при необходимости добавьте логин и пароль. Нажмите «Проверить и сохранить».",
                "On Home, tap Paste from clipboard or Enter manually. Enter the address and port, add credentials if needed, then tap Check and save."))
        }
        Answer(1,R.drawable.vad_layout_grid,s.t("Как открыть сервис?","How do I open a service?")) {
            Note(s.t("Подключитесь и выберите приложение или сайт. Карандаш рядом с быстрым доступом меняет избранное. Если приложение не установлено, ярлык откроет сайт.",
                "Connect and choose an app or website. Use the pencil by Quick access to change favorites. Missing apps open on the web."))
        }
        Answer(2,R.drawable.vad_route,s.t("Что работает напрямую?","What connects directly?")) {
            Note(s.t("Российские сети и сайты, а также игровые домены работают напрямую. В разделе «Правила» можно добавить приложения и домены. Поддомены тоже учитываются.",
                "Russian networks, sites and game domains connect directly. Add apps and domains in Routing. Subdomains are included."))
        }
        Answer(3,R.drawable.vad_cable,s.t("Зачем значок VPN?","Why is there a VPN icon?")) {
            Note(s.t("Локальный профиль Android задаёт прокси для совместимых приложений без общего туннелирования и отдельно направляет трафик Facebook и Messenger через прокси.",
                "The local Android profile sets a proxy for supported apps without full tunneling and routes Facebook and Messenger traffic through the proxy."))
        }
        Answer(4,R.drawable.logo_telegram,s.t("Как настроить Telegram?","How do I set up Telegram?")) {
            Note(s.t("Включите Telegram в разделе «Подключение» и откройте его из Relay. Подтвердите SOCKS5. После отключения Relay выключите прокси в Telegram.",
                "Enable Telegram under Connection, launch it from Relay and accept SOCKS5. Disable the Telegram proxy after disconnecting Relay."))
        }
        Answer(5,R.drawable.vad_server,s.t("Как поделиться прокси?","How do I share a proxy?")) {
            Note(s.t("На главной нажмите имя прокси, затем «Поделиться профилем». Выберите Relay или URL. Передавайте ссылку только тем, кому доверяете доступ.",
                "Tap the proxy name on Home, then Share saved profile. Choose Relay or URL. Only share the link with trusted recipients."))
        }
        Answer(6,R.drawable.vad_refresh_cw,s.t("Пропал интернет","I lost internet access")) {
            Note(s.t("Отключите прокси и подключитесь снова. Перед удалением Relay отключите прокси. Сброс с компьютера через ADB доступен командой",
                "Disconnect and reconnect. Turn off the proxy before uninstalling Relay. To reset from a computer using ADB, run"))
            SelectionContainer { Note("adb shell settings put global http_proxy :0") }
        }
    }
}
