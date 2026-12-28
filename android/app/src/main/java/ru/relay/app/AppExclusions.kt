package ru.relay.app

import android.content.pm.ApplicationInfo
import androidx.compose.animation.animateColorAsState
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

// Keep the alphabetical order of unselected rows, including ties and filtered results.
private fun orderedApps(matches: List<Entry>, selection: List<String>): List<Entry> {
    val rank = selection.withIndex().associate { it.value to it.index }
    return matches.sortedBy { rank[it.id] ?: Int.MAX_VALUE }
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
    val ownPackage = LocalContext.current.packageName
    val p = Colors.current
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded=true)
    val scope = rememberCoroutineScope()
    val scroll = rememberLazyListState()
    var query by rememberSaveable { mutableStateOf("") }
    var selected by rememberSaveable { mutableStateOf(ArrayList(initial.distinct())) }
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
                val packages = pm.getInstalledApplications(0).filterNot { it.packageName == ownPackage }.map { app ->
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
    val matches = remember(entries,query) {
        val needle = query.trim()
        entries.orEmpty().filter { it.label.contains(needle,true) || it.id.contains(needle,true) }
    }
    val rows = remember(matches,selected) { orderedApps(matches,selected) }
    val checkedIds = remember(selected) { selected.toSet() }
    fun toggle(id: String, on: Boolean) {
        val next = ArrayList(selected)
        next.remove(id)
        if (on) next.add(0,id)
        val first = scroll.firstVisibleItemIndex
        val offset = scroll.firstVisibleItemScrollOffset
        val anchor = rows.getOrNull(first)?.id
        // LazyColumn would follow the key all the way to its new rank if the
        // first (possibly clipped) row was tapped. Pin its slot in that case.
        val target = when {
            first == 0 && offset == 0 -> 0
            anchor == null || anchor == id -> first
            else -> orderedApps(matches,next).indexOfFirst { it.id == anchor }.coerceAtLeast(0)
        }
        selected = next
        scroll.requestScrollToItem(target,offset)
    }
    // Scrolling back to the pinned apps must not drag the sheet away and lose the draft.
    ModalBottomSheet(onDismissRequest=dismiss, sheetState=sheet, sheetGesturesEnabled=false,
        dragHandle=null, containerColor=p.surface,
        contentColor=p.ink,shape=RoundedCornerShape(topStart=26.dp,topEnd=26.dp)) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.78f).imePadding().padding(horizontal=18.dp)) {
            Row(Modifier.padding(top=10.dp).heightIn(min=48.dp),verticalAlignment=Alignment.CenterVertically) {
                IconButton(onClick=dismiss) {
                    Glyph(R.drawable.vad_arrow_left,s.t("Назад","Back"),23,p.ink)
                }
                Text(s.t("Приложения","Apps"),Modifier.weight(1f),fontSize=20.sp,fontWeight=FontWeight.Bold)
                if(selected.isNotEmpty()) TextButton(onClick={ selected=arrayListOf(); scroll.requestScrollToItem(0) }) {
                    Text(s.t("Сбросить","Reset"),color=p.accent)
                }
            }
            Note(s.t("Выбранные приложения работают напрямую. Игры, лаунчеры и платёжные приложения добавляются автоматически.","Selected apps connect directly. Games, launchers and payment apps are added automatically."))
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
                            val checked=app.id in checkedIds
                            val tint by animateColorAsState(if(checked)p.accent.copy(.10f) else Color.Transparent,label="selected")
                            Row(Modifier.fillMaxWidth()
                                .background(tint,RoundedCornerShape(14.dp))
                                .toggleable(checked,role=Role.Checkbox) { on -> toggle(app.id,on) }
                                .padding(start=10.dp,end=12.dp,top=10.dp,bottom=10.dp),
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
