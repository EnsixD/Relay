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
private fun Page(s: Screen, title: String, close: ()->Unit, footer: @Composable ()->Unit = {}, body: @Composable ColumnScope.()->Unit) {
    val p=Colors.current
    Column(Modifier.fillMaxSize().background(p.bg).safeDrawingPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal=6.dp).height(62.dp), verticalAlignment=Alignment.CenterVertically) {
            IconButton(onClick=close,enabled=!s.busy,modifier=Modifier.rotate(225f)) {
                Glyph(R.drawable.ic_arrow,s.t("Назад","Back"),23,p.ink)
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
private fun Section(title: String,icon: Int,body: @Composable ColumnScope.()->Unit) {
    val p=Colors.current
    Column(Modifier.fillMaxWidth().background(p.surface,RoundedCornerShape(20.dp)).padding(16.dp),
        verticalArrangement=Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(9.dp)) {
            Glyph(icon,null,19,p.accent)
            Text(title,fontSize=17.sp,fontWeight=FontWeight.Bold)
        }
        body()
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
    Page(s,s.t("Как пользоваться","How to use Relay"),close) {
        Section(s.t("Добавьте прокси","Add a proxy"),R.drawable.ic_plus) {
            Note(s.t("Вставьте ссылку Relay, HTTP, HTTPS или SOCKS5. Можно выбрать текстовый файл. Нажмите «Проверить и сохранить».",
                "Paste a Relay, HTTP, HTTPS or SOCKS5 link, or import a text file. Tap Check and save."))
            Note(s.t("После проверки карточка покажет задержку. Карандаш меняет адрес, круговая стрелка проверяет связь.",
                "The card shows latency. Use the pencil to change the address and the circular arrow to check connectivity."))
        }
        Section(s.t("Приложения и сайты","Apps and sites"),R.drawable.ic_grid) {
            Note(s.t("На Android 10+ «Прокси Android» включается в 1 нажатие без ПК и ADB (локальный прокси-профиль без туннелирования). На вкладке «Сайты» ссылки открываются в Firefox, если он установлен.",
                "On Android 10+, Android proxy activates in one tap without PC or ADB (proxy-only profile without tunneling). Web opens links in Firefox when installed."))
            Note(s.t("Relay работает с приложениями, которые учитывают системный HTTP-прокси. Прямые UDP-соединения он не перехватывает.",
                "Apps must respect the system HTTP proxy. Direct UDP connections are unaffected."))
        }
        Section("Telegram",R.drawable.ic_arrow) {
            Note(s.t("В разделе «Приложения» нажмите «Открыть» рядом с Telegram и подтвердите подключение в Telegram. После отключения Relay выключите SOCKS5 в Telegram.",
                "Tap Open next to Telegram, then confirm in Telegram. Disable SOCKS5 in Telegram after disconnecting Relay."))
        }
        Section(s.t("Отправьте ссылку","Share a link"),R.drawable.ic_globe) {
            Note(s.t("В настройках выберите Relay для короткой ссылки или URL для старой версии. Отправляйте ссылку только тем, кому доверяете доступ к серверу.",
                "Choose Relay for a short link or URL for older versions. Share only with people you trust to access your server."))
        }
        Section(s.t("Если пропал интернет","Troubleshooting"),R.drawable.ic_refresh) {
            Note(s.t("Отключите прокси и подключитесь снова. Перед удалением или принудительной остановкой нажмите «Отключиться». Другие приложения на устройстве могут использовать локальный HTTP-порт.",
                "Disconnect and reconnect. Disconnect before uninstalling or force-stopping. Other apps can reach your local HTTP port."))
            SelectionContainer { Note(s.t("Сброс прокси Relay с компьютера","Clear the Relay proxy from a computer")+"\nadb shell settings put global http_proxy :0") }
        }
    }
}