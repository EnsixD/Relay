package ru.relay.app

import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*
import ru.relay.design.*

private data class Entry(val info: ApplicationInfo, val label: String, val iconKey: Int?) {
    val id get() = info.packageName
}

private fun thumbnail(icon: android.graphics.drawable.Drawable, px: Int): Bitmap {
    val bitmap=Bitmap.createBitmap(px,px,Bitmap.Config.ARGB_8888)
    icon.mutate().apply {
        setBounds(0,0,px,px)
        draw(android.graphics.Canvas(bitmap))
    }
    return bitmap
}

@Composable
private fun AppIcon(entry: Entry) {
    val pm = LocalContext.current.packageManager
    val px = with(androidx.compose.ui.platform.LocalDensity.current) { 40.dp.roundToPx() }
    // Rasterize adaptive icons only for visible rows, off the UI thread.
    val icon by produceState<ImageBitmap?>(null, entry.id, px) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                thumbnail(entry.info.loadIcon(pm),px).asImageBitmap()
            }.getOrNull()
        }
    }
    Box(Modifier.size(40.dp), contentAlignment=Alignment.Center) {
        icon?.let { Image(it,null,Modifier.fillMaxSize()) }
            ?: Text(entry.label.take(1),color=Colors.current.accent)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppExclusions(s: Screen, initial: List<String>, dismiss: ()->Unit, save: (List<String>)->Unit) {
    val pm = LocalContext.current.packageManager
    val p = Colors.current
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded=true)
    val scope = rememberCoroutineScope()
    val scroll = rememberLazyListState()
    var query by rememberSaveable { mutableStateOf("") }
    var selected by remember { mutableStateOf(initial) }
    var failed by remember { mutableStateOf(false) }
    val entries by produceState<List<Entry>?>(null) {
        value = withContext(Dispatchers.IO) {
            try {
                // Some system packages bundle a copy of the same generic robot
                // under their own resource ID. Group repeated system icons last.
                fun signature(drawable: android.graphics.drawable.Drawable): Int {
                    val pixels = IntArray(24*24)
                    thumbnail(drawable,24).getPixels(pixels,0,24,0,0,24,24)
                    return pixels.contentHashCode()
                }
                val standard=signature(pm.defaultActivityIcon)
                @Suppress("DEPRECATION")
                val packages = pm.getInstalledApplications(0).map { app ->
                    ensureActive()
                    val iconKey = when {
                        app.icon == 0 || app.icon == android.R.drawable.sym_def_app_icon -> standard
                        app.flags and ApplicationInfo.FLAG_SYSTEM == 0 -> null
                        else -> runCatching { signature(app.loadIcon(pm)) }.getOrDefault(standard)
                    }
                    Entry(app,runCatching { app.loadLabel(pm).toString() }.getOrDefault(app.packageName),iconKey)
                }
                val repeated=packages.mapNotNull { it.iconKey }.groupingBy { it }.eachCount()
                packages.sortedWith(compareBy<Entry>({
                    it.iconKey == standard || (repeated[it.iconKey] ?: 0) > 1
                },{ it.label.lowercase() },{ it.id }))
            } catch (_: Exception) { null }
        }
        failed = value == null
    }
    val rows = remember(entries,selected,query) {
        val rank = selected.withIndex().associate { it.value to it.index }
        entries.orEmpty().filter { it.label.contains(query.trim(),true) || it.id.contains(query.trim(),true) }
            .sortedBy { rank[it.id] ?: Int.MAX_VALUE }
    }
    ModalBottomSheet(onDismissRequest=dismiss, sheetState=sheet, containerColor=p.surface,
        contentColor=p.ink,shape=RoundedCornerShape(topStart=26.dp,topEnd=26.dp)) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.78f).imePadding().padding(horizontal=18.dp)) {
            Row(Modifier.heightIn(min=48.dp),verticalAlignment=Alignment.CenterVertically) {
                Text(s.t("Исключения приложений","App exclusions"),Modifier.weight(1f),fontSize=20.sp,fontWeight=FontWeight.Bold)
                if(selected.isNotEmpty()) TextButton(onClick={ selected=emptyList(); scroll.requestScrollToItem(0) }) {
                    Text(s.t("Сбросить","Reset"),color=p.accent)
                }
            }
            Note(s.t("Выбранные приложения работают без прокси Android.","Selected apps bypass the Android proxy."))
            OutlinedTextField(query,{ query=it; scroll.requestScrollToItem(0) },
                Modifier.fillMaxWidth().padding(vertical=12.dp),singleLine=true,shape=RoundedCornerShape(16.dp),
                placeholder={Text(s.t("Название или пакет","App name or package"))},
                trailingIcon={ if(query.isNotEmpty()) TextButton(onClick={query=""; scroll.requestScrollToItem(0)}) { Text("×",fontSize=22.sp) } })
            Box(Modifier.weight(1f).fillMaxWidth(),contentAlignment=Alignment.Center) {
                when {
                    failed -> Note(s.t("Не удалось загрузить приложения","Could not load apps"))
                    entries==null -> CircularProgressIndicator()
                    rows.isEmpty() -> Note(s.t("Ничего не найдено","No matches"))
                    else -> LazyColumn(Modifier.fillMaxSize(),state=scroll) {
                        items(rows,key={it.id}) { app ->
                            val checked=app.id in selected
                            Row(Modifier.animateItem().fillMaxWidth()
                                .background(if(checked)p.accent.copy(.10f) else Color.Transparent,RoundedCornerShape(14.dp))
                                .toggleable(checked,role=Role.Checkbox) { on ->
                                    selected=if(on) listOf(app.id)+selected else selected-app.id
                                    if(on) scroll.requestScrollToItem(0)
                                }.padding(start=10.dp,end=12.dp,top=10.dp,bottom=10.dp),
                                verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                                AppIcon(app)
                                Column(Modifier.weight(1f)) {
                                    Text(app.label,fontSize=15.sp,fontWeight=FontWeight.SemiBold,maxLines=1,overflow=TextOverflow.Ellipsis)
                                    Text(app.id,color=p.muted,fontSize=12.sp,maxLines=1,overflow=TextOverflow.Ellipsis)
                                }
                                Checkbox(checked,null)
                            }
                        }
                    }
                }
            }
            Action(s.t("Готово","Done") + if(selected.isNotEmpty()) " · ${selected.size}" else "",{
                scope.launch { sheet.hide(); save(selected) }
            },Modifier.fillMaxWidth().padding(vertical=12.dp),primary=true)
        }
    }
}
