package ru.relay.app

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import ru.relay.design.*

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.*
import androidx.activity.compose.LocalActivity
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import android.content.ClipboardManager

@Composable
fun Editor(s: Screen,m: RelayModel,fromClipboard: Boolean,close: ()->Unit,saved: ()->Unit) {
    val context=LocalContext.current
    val window=LocalActivity.current?.window
    DisposableEffect(window) {
        val added=window!=null && (window.attributes.flags and FLAG_SECURE)==0
        if(added)window?.addFlags(FLAG_SECURE)
        onDispose { if(added)window?.clearFlags(FLAG_SECURE) }
    }
    val p=Colors.current
    var raw by remember { mutableStateOf("") }
    var manual by remember { mutableStateOf(!fromClipboard) }
    var host by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("") }
    var auth by remember { mutableStateOf(false) }
    var user by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    val value=if(manual) {
        val server=if(':' in host && !host.startsWith("[")) "[$host]" else host
        val credentials=if(auth && (user.isNotEmpty() || password.isNotEmpty()))
            android.net.Uri.encode(user)+":"+android.net.Uri.encode(password)+"@" else ""
        if(host.isBlank() || port.isBlank()) "" else "$credentials$server:$port"
    } else raw
    var visible by remember { mutableStateOf(false) }
    var scheme by remember { mutableStateOf(s.scheme) }
    var confirm by remember { mutableStateOf(false) }
    val protocols=listOf("http","https","socks5")
    fun input(text: String) {
        m.notice("")
        confirm=false
        manual=false
        raw=text.trim().take(2049)
        val prefix=raw.substringBefore("://").lowercase()
        if(prefix in protocols)scheme=prefix
        if(prefix=="socks5h")scheme="socks5"
    }
    fun paste() {
        val clip=runCatching {context.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text}.getOrNull()
        if(clip.isNullOrBlank())m.notice(s.t("В буфере обмена нет текста.","No text in the clipboard."))
        else { visible=false;input(clip.toString()) }
    }
    LaunchedEffect(Unit) { if(fromClipboard)paste() }
    val file=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri!=null)m.read(uri) { visible=false;input(it) }
    }
    val parsed=remember(value,scheme) {
        if(value.length in 1..2048)runCatching { Engine.parse(value,scheme) }.getOrNull() else null
    }
    val back={ if(s.busy)m.cancelCheck() else close() }
    Page(s,if(s.hasProxy)s.t("Изменить прокси","Edit proxy") else s.t("Добавить прокси","Add proxy"),back) {
        if(s.hasProxy) {
            var expanded by rememberSaveable { mutableStateOf(false) }
            var compactLink by rememberSaveable { mutableStateOf(true) }
            SettingGroup {
                SettingRow(R.drawable.vad_server,s.name.ifBlank{s.address},
                    s.t("Поделиться профилем","Share saved profile"),
                    Modifier.clickable(enabled=!s.busy){expanded=!expanded}) {
                    Box(Modifier.rotate(if(expanded)90f else 0f)) {
                        Glyph(R.drawable.vad_chevron_right,null,17,p.muted)
                    }
                }
                AnimatedVisibility(expanded) {
                    Column(Modifier.padding(start=14.dp,end=14.dp,bottom=14.dp),
                        verticalArrangement=Arrangement.spacedBy(12.dp)) {
                        Segments(listOf("Relay","URL"),if(compactLink)0 else 1){ compactLink=it==0 }
                        Note(s.t("Ссылка содержит данные для входа.","The link includes sign-in details."))
                        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            Action(s.t("Копировать","Copy"),{m.share(compactLink,true)},Modifier.weight(1f))
                            Action(s.t("Поделиться","Share"),{m.share(compactLink,false)},Modifier.weight(1f),primary=true)
                        }
                    }
                }
            }
            SettingTitle(s.t("Новый адрес","New address"))
        }
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(9.dp)) {
            Action(s.t("Из буфера","Paste"),::paste,Modifier.weight(1f),symbol=R.drawable.vad_clipboard,enabled=!s.busy)
            Action(s.t("Из файла","Import file"),{file.launch(arrayOf("text/*","application/octet-stream"))},
                Modifier.weight(1f),enabled=!s.busy)
        }
        Segments(listOf(s.t("Вручную","Manual"),s.t("Ссылка","Link")),if(manual)0 else 1) {
            if(!s.busy) { manual=it==0; visible=false; m.notice("") }
        }
        Text(s.t("Протокол","Protocol"),Modifier.padding(top=10.dp),fontWeight=FontWeight.SemiBold)
        val compact=value.startsWith("relay://",true)
        if(compact) Note(parsed?.optString("scheme")?.uppercase() ?: "Relay")
        else Segments(protocols.map {it.uppercase()},protocols.indexOf(scheme)) {
            if(!s.busy) {
                scheme=protocols[it]
                if(!manual)input(value.replace(Regex("^(https?|socks5h?)://",RegexOption.IGNORE_CASE),scheme+"://"))
            }
        }
        AnimatedContent(manual,label="entryMode") { fields ->
            if(fields) Column(verticalArrangement=Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(host,{
                        if(it.contains("://")||it.matches(Regex("[^:]+:[0-9]+(:.*)?"))) input(it)
                        else {host=it.trim().take(255);m.notice("")}
                    },Modifier.weight(1f),singleLine=true,enabled=!s.busy,
                        keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Uri,imeAction=ImeAction.Next),
                        label={Text(s.t("Сервер","Server"))},placeholder={Text("proxy.example")},shape=RoundedCornerShape(14.dp))
                    OutlinedTextField(port,{port=it.filter(Char::isDigit).take(5);m.notice("")},
                        Modifier.width(102.dp),singleLine=true,enabled=!s.busy,
                        keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number,imeAction=ImeAction.Done),
                        label={Text(s.t("Порт","Port"))},placeholder={Text("1080")},shape=RoundedCornerShape(14.dp))
                }
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable(enabled=!s.busy) {
                    auth=!auth;visible=false;m.notice("")
                }.padding(horizontal=5.dp),verticalAlignment=Alignment.CenterVertically) {
                    Text(s.t("Логин и пароль","Username and password"),Modifier.weight(1f))
                    Switch(checked=auth,onCheckedChange=null,enabled=!s.busy)
                }
                AnimatedVisibility(auth) {
                    Column(verticalArrangement=Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(user,{user=it;m.notice("")},Modifier.fillMaxWidth(),singleLine=true,enabled=!s.busy,
                            label={Text(s.t("Логин","Username"))},shape=RoundedCornerShape(14.dp))
                        OutlinedTextField(password,{password=it;m.notice("")},Modifier.fillMaxWidth(),singleLine=true,enabled=!s.busy,
                            keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password),
                            visualTransformation=if(visible)VisualTransformation.None else PasswordVisualTransformation(),
                            label={Text(s.t("Пароль","Password"))},shape=RoundedCornerShape(14.dp),
                            trailingIcon={IconButton(onClick={visible=!visible}) {
                                Glyph(if(visible)R.drawable.ic_hide else R.drawable.ic_eye,s.t("Видимость","Visibility"))
                            }})
                    }
                }
            } else OutlinedTextField(raw,::input,Modifier.fillMaxWidth(),singleLine=true,enabled=!s.busy,
            keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password,imeAction=ImeAction.Done),
            visualTransformation=if(visible)VisualTransformation.None else PasswordVisualTransformation(),
            shape=RoundedCornerShape(15.dp),label={Text(s.t("Адрес или ссылка","Address or link"))},
            placeholder={Text("host:port")},trailingIcon={IconButton(onClick={visible=!visible}) {
                Glyph(if(visible)R.drawable.ic_hide else R.drawable.ic_eye,s.t("Видимость","Visibility"))
            }})
        }
        if(!manual) AnimatedContent(parsed!=null,label="proxyPreview") { ok ->
            if(ok && parsed!=null) Row(Modifier.fillMaxWidth().background(p.surface,RoundedCornerShape(16.dp))
                .padding(16.dp),verticalAlignment=Alignment.CenterVertically) {
                Glyph(R.drawable.vad_server,null,23,p.accent)
                Column(Modifier.weight(1f).padding(start=12.dp)) {
                    Text(parsed.optString("server"),fontWeight=FontWeight.SemiBold,maxLines=2,overflow=TextOverflow.Ellipsis)
                    Note(parsed.optString("scheme").uppercase()+" · "+s.t("Порт ","Port ")+parsed.optInt("server_port"))
                }
            } else Note(s.t("Вставьте ссылку Relay или введите адрес в формате сервер:порт или сервер:порт:логин:пароль.",
                "Paste a Relay link or enter host:port or host:port:user:password."))
        }
        if(s.error.isNotBlank()) Text(s.error,color=MaterialTheme.colorScheme.error,fontSize=14.sp)
        if(s.busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            TextButton(onClick=m::cancelCheck) { Text(s.t("Отменить","Cancel")) }
        } else Action(s.t("Проверить и сохранить","Check and save"),{
            if(parsed==null)m.notice(s.t("Проверьте адрес, порт и протокол.","Check the address, port and protocol."))
            else m.save(value,scheme,saved)
        },Modifier.fillMaxWidth().heightIn(min=48.dp),primary=true,enabled=value.isNotBlank())
        if(s.hasProxy && !s.busy) {
            if(!confirm)TextButton(onClick={confirm=true}) {
                Text(s.t("Удалить прокси","Forget proxy"),color=MaterialTheme.colorScheme.error)
            }
            AnimatedVisibility(confirm) {
                Column(Modifier.fillMaxWidth().background(p.surface,RoundedCornerShape(16.dp)).padding(14.dp)) {
                    Text(s.t("Удалить сохранённый прокси с телефона?","Remove saved proxy from this device?"))
                    Row {
                        TextButton(onClick={confirm=false}) {Text(s.t("Отмена","Cancel"))}
                        TextButton(onClick={m.forget(close)}) {Text(s.t("Удалить","Forget"),color=MaterialTheme.colorScheme.error)}
                    }
                }
            }
        }
    }
}
