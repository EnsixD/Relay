package ru.relay.app

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.animation.core.*
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.*
import ru.relay.design.*

@Composable
private fun Panel(s: Screen,title: String,close: ()->Unit,secret: Boolean=false,
                  footer: @Composable ()->Unit = {}, body: @Composable ColumnScope.()->Unit) {
    val p=Colors.current
    Dialog(onDismissRequest=close,properties=DialogProperties(
        usePlatformDefaultWidth=false,securePolicy=if(secret)SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit)) {
        val enter=remember { Animatable(0f) }
        LaunchedEffect(Unit) { enter.animateTo(1f,tween(235,easing=LinearOutSlowInEasing)) }
        Surface(Modifier.padding(14.dp).widthIn(max=530.dp).fillMaxWidth().imePadding().graphicsLayer {
            alpha=enter.value
            translationY=(1-enter.value)*14.dp.toPx()
        },
            shape=RoundedCornerShape(24.dp),color=p.surface) {
            Column(Modifier.padding(18.dp),verticalArrangement=Arrangement.spacedBy(9.dp)) {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Text(title,Modifier.weight(1f),fontSize=21.sp,fontWeight=FontWeight.Bold)
                    IconButton(onClick=close) { Glyph(R.drawable.ic_close,s.t("Закрыть","Close")) }
                }
                Column(Modifier.weight(1f,false).verticalScroll(rememberScrollState()),
                    verticalArrangement=Arrangement.spacedBy(8.dp),content=body)
                if(s.error.isNotBlank()) Text(s.error,color=MaterialTheme.colorScheme.error,fontSize=14.sp)
                if(s.busy) {
                    if(s.progress.isNotBlank()) Text(s.progress,fontSize=13.sp)
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                footer()
            }
        }
    }
}

@Composable
private fun Choice(options: List<String>,index: Int,select: (Int)->Unit) {
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(5.dp)) {
        options.forEachIndexed { i,text ->
            Action(text,{select(i)},Modifier.weight(1f),primary=i==index,compact=true)
        }
    }
}

@Composable
fun Editor(s: Screen,m: RelayModel,close: ()->Unit,saved: ()->Unit) {
    var value by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }
    var scheme by remember { mutableStateOf(s.scheme) }
    var confirm by remember { mutableStateOf(false) }
    val protocols=listOf("http","https","socks5")
    val file=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri!=null)m.read(uri) { value=it;scheme=it.substringBefore("://").lowercase().takeIf(protocols::contains)?:scheme }
    }
    if(confirm) {
        Panel(s,s.t("Удалить прокси?","Forget proxy?"),{confirm=false}) {
            Text(s.t("Сохранённое подключение будет удалено с телефона.","The saved connection will be removed from this device."))
            Action(s.t("Удалить","Forget"),{m.forget(close)},Modifier.fillMaxWidth(),primary=true,enabled=!s.busy)
        }
        return
    }
    Panel(s,if(s.hasProxy)s.t("Заменить прокси","Replace proxy") else s.t("Добавить прокси","Add proxy"),{
        if(s.busy) m.cancelCheck()
        close()
    },true,footer={
        Action(s.t("Проверить и сохранить","Check and save"),{m.save(value,scheme,saved)},
            Modifier.fillMaxWidth(),primary=true,enabled=value.isNotBlank()&&!s.busy)
    }) {
        Choice(protocols.map { it.uppercase() },protocols.indexOf(scheme)) {
            scheme=protocols[it]
            value=value.replace(Regex("^(https?|socks5h?)://",RegexOption.IGNORE_CASE),scheme+"://")
        }
        OutlinedTextField(value,{ input ->
            value=input.take(2048).trim()
            val prefix=value.substringBefore("://").lowercase()
            if(prefix in protocols)scheme=prefix
            if(prefix=="socks5h")scheme="socks5"
        },Modifier.fillMaxWidth(),singleLine=true,enabled=!s.busy,
            visualTransformation=if(visible)VisualTransformation.None else PasswordVisualTransformation(),
            label={Text(s.t("Адрес прокси","Proxy address"))},placeholder={Text("user:password@host:port")},
            trailingIcon={IconButton(onClick={visible=!visible}) {
                Glyph(if(visible)R.drawable.ic_hide else R.drawable.ic_eye,s.t("Видимость","Visibility"))
            }})
        TextButton(onClick={file.launch(arrayOf("text/*","application/octet-stream"))}) { Text(s.t("Из файла","Import file")) }
        if(s.hasProxy) TextButton(onClick={confirm=true}) {
            Text(s.t("Удалить прокси","Forget proxy"),color=MaterialTheme.colorScheme.error)
        }
    }
}
