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

import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.*
import androidx.compose.ui.platform.LocalFocusManager

@Composable
private fun ServiceLogo(s: Screen, item: Service, size: Dp) {
    val icon=s.launcherIcons[item.pkg]
    val p=Colors.current
    val shape=RoundedCornerShape(size*.255f)
    val mono=item.title in listOf("ChatGPT","Grok","X")
    Box(Modifier.size(size).clip(shape).background(p.action)
        .border(.65.dp,p.ink.copy(.10f),shape),contentAlignment=Alignment.Center) {
        if(icon!=null) {
            Image(icon,null,Modifier.fillMaxSize(),filterQuality=FilterQuality.Medium)
        } else {
            Image(painterResource(item.icon),null,Modifier.fillMaxSize(if(mono).71f else .76f),
                colorFilter=if(mono) ColorFilter.tint(p.ink) else null)
        }
    }
}

private fun favorites(context: android.content.Context): List<String> {
    val selection=context.getSharedPreferences("appearance",0).getString("favorites",null)
    return selection?.split('|')?.filter { key -> services.any { it.pkg==key } }?.distinct()?.take(5)
        ?: services.filter { it.title in listOf("ChatGPT","Claude","Telegram","Discord","YouTube") }.map { it.pkg }
}

@Composable
internal fun QuickAccess(s: Screen,customize: ()->Unit,launch: (Service)->Unit) {
    val p=Colors.current
    val ctx=LocalContext.current
    val items=remember { favorites(ctx).mapNotNull { pkg -> services.find { it.pkg==pkg } } }
    Column(Modifier.widthIn(max=530.dp).fillMaxWidth().padding(bottom=12.dp)) {
        HorizontalDivider(color=p.border,thickness=.75.dp)
        Row(Modifier.fillMaxWidth().padding(start=6.dp,top=6.dp),verticalAlignment=Alignment.CenterVertically) {
            Text(s.t("Быстрый доступ","Quick access"),Modifier.weight(1f),fontSize=16.sp,fontWeight=FontWeight.SemiBold)
            IconButton(onClick=customize) { Glyph(R.drawable.vad_pencil,s.t("Настроить","Customize"),18,p.muted) }
        }
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceEvenly) {
            items.forEach { item ->
                Column(Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).clickable { launch(item) }
                    .padding(vertical=7.dp),horizontalAlignment=Alignment.CenterHorizontally) {
                    ServiceLogo(s,item,38.dp)
                    Text(item.title,Modifier.padding(top=7.dp),fontSize=12.sp,lineHeight=16.sp,
                        maxLines=1,overflow=TextOverflow.Ellipsis,color=p.ink.copy(.9f))
                }
            }
        }
        if(items.isEmpty()) TextButton(onClick=customize) { Text(s.t("Выбрать сервисы","Choose services")) }
    }
}

@Composable
internal fun EditShortcuts(s: Screen, close: ()->Unit) {
    val ctx=LocalContext.current
    val p=Colors.current
    var items by rememberSaveable { mutableStateOf(ArrayList(favorites(ctx))) }
    Page(s,s.t("Быстрый доступ","Quick access"),close,footer={
        Action(s.t("Готово","Done"),{
            ctx.getSharedPreferences("appearance",0).edit().putString("favorites",items.joinToString("|")).apply()
            close()
        },Modifier.fillMaxWidth().padding(14.dp),primary=true)
    }) {
        Note(s.t("Выберите до пяти сервисов. Если приложения нет, откроется сайт.",
            "Choose up to five services. Web opens when an app is missing."))
        services.forEach { item ->
            val position=items.indexOf(item.pkg)
            val selected=position>=0
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(p.surface)
                .selectable(selected,enabled=selected||items.size<5,role=Role.Checkbox) {
                    items=ArrayList(if(selected)items-item.pkg else items+item.pkg)
                }.padding(14.dp),verticalAlignment=Alignment.CenterVertically) {
                ServiceLogo(s,item,30.dp)
                Text(item.title,Modifier.weight(1f).padding(horizontal=14.dp))
                Box(Modifier.size(24.dp).background(if(selected)p.accent else p.action,CircleShape),contentAlignment=Alignment.Center) {
                    if(selected) Text((position+1).toString(),color=MaterialTheme.colorScheme.onPrimary,fontSize=13.sp)
                    else Glyph(R.drawable.vad_plus,null,15,if(items.size<5)p.muted else p.muted.copy(.36f))
                }
            }
        }
    }
}

@Composable
internal fun Catalog(s: Screen,web: Boolean,address: String,update: (String)->Unit,launch: (Service?,Boolean)->Unit) {
    val p=Colors.current
    val focus=LocalFocusManager.current
    val open={if(address.isNotBlank()){focus.clearFocus();launch(null,true)}}
    LazyColumn(Modifier.fillMaxSize(),contentPadding=PaddingValues(horizontal=18.dp,vertical=14.dp)) {
        item {
            Text(if(web)s.t("Сайты","Web") else s.t("Приложения","Apps"),Modifier.padding(vertical=10.dp),
                fontSize=26.sp,letterSpacing=(-.6).sp,fontWeight=FontWeight.SemiBold)
            if(web) OutlinedTextField(address,update,Modifier.fillMaxWidth().padding(vertical=10.dp),singleLine=true,
                placeholder={ Text("https://example.org") },shape=RoundedCornerShape(15.dp),
                keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Uri,imeAction=ImeAction.Go),
                keyboardActions=KeyboardActions(onGo={open()}),
                trailingIcon={IconButton(onClick=open,enabled=address.isNotBlank()) { Glyph(R.drawable.ic_arrow,s.t("Открыть","Open")) } })
            if(s.error.isNotBlank()) Text(s.error,Modifier.padding(vertical=10.dp),color=MaterialTheme.colorScheme.error,fontSize=14.sp)
        }
        items(services,key={it.pkg}) { item ->
            val installed=item.pkg in s.installed
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable { launch(item,web) }
                .padding(vertical=13.dp,horizontal=5.dp),verticalAlignment=Alignment.CenterVertically) {
                ServiceLogo(s,item,36.dp)
                Column(Modifier.weight(1f).padding(horizontal=14.dp)) {
                    Text(item.title,fontWeight=FontWeight.SemiBold,fontSize=16.sp)
                    if(web) Text(item.url,color=p.muted,fontSize=13.sp)
                }
                if(web) Glyph(R.drawable.ic_arrow,s.t("Открыть","Open"),17,p.muted)
                else Text(if(installed)s.t("Открыть","Open") else s.t("Установить","Install"),
                    fontSize=14.sp,color=if(installed)p.accent else p.muted)
            }
            HorizontalDivider(Modifier.padding(start=55.dp),color=p.border,thickness=.55.dp)
        }
    }
}

@Composable
internal fun SettingsMenu(s: Screen, select: (Int)->Unit) {
    val p=Colors.current
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp),
        verticalArrangement=Arrangement.spacedBy(10.dp)) {
        Text(s.t("Настройки","Settings"),Modifier.padding(vertical=10.dp),fontSize=26.sp,
            fontWeight=FontWeight.SemiBold,letterSpacing=(-.6).sp)
        @Composable fun Entry(id: Int,icon: Int,title: String,summary: String) {
            SettingRow(icon,title,summary,Modifier.clickable { select(id) }) {
                Glyph(R.drawable.vad_chevron_right,null,17,p.muted)
            }
        }
        SettingGroup {
            Entry(3,R.drawable.vad_cable,s.t("Подключение","Connection"),
                s.t("Прокси Android и Telegram","Android proxy and Telegram"))
            RowDivider()
            Entry(1,R.drawable.vad_route,s.t("Правила","Routing"),
                s.t("Исключения сайтов и приложений","Site and app exclusions"))
            RowDivider()
            Entry(2,R.drawable.vad_palette,s.t("Оформление","Appearance"),
                s.t(if(s.light)"Светлая тема" else "Тёмная тема",if(s.light)"Light theme" else "Dark theme")+
                    "  ·  "+if(s.ru)"Русский" else "English")
        }
        Spacer(Modifier.height(2.dp))
        SettingGroup {
            Entry(-1,R.drawable.vad_circle_question_mark,s.t("Справка","Help"),
                s.t("Ответы на частые вопросы","Frequently asked questions"))
        }
        val context=LocalContext.current
        val version=remember { context.packageManager.getPackageInfo(context.packageName,0).versionName }
        Text("Relay  $version",Modifier.align(Alignment.CenterHorizontally).padding(top=8.dp),
            color=p.muted,fontSize=12.sp)
        if(s.error.isNotBlank()) Note(s.error)
    }
}
