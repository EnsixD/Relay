package ru.relay.app

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.util.LruCache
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*
import ru.relay.design.*

internal class AppEntry(val info: ApplicationInfo, val label: String) {
    val id = info.packageName
    val sortName = label.lowercase()
}

// Kept by RelayModel across sheet and settings visits, never written to disk.
internal class AppCatalog(private val context: Context) {
    private val pm = context.packageManager
    private val icons = LruCache<Pair<AppEntry,Int>,ImageBitmap>(64)
    private var locale = ""
    var entries by mutableStateOf<List<AppEntry>?>(null)
        private set
    var failed by mutableStateOf(false)
        private set

    @Suppress("DEPRECATION")
    suspend fun refresh() {
        val language = context.resources.configuration.locales.toLanguageTags()
        val previous = if (language == locale) entries.orEmpty() else emptyList()
        try {
            entries = withContext(Dispatchers.IO) {
                val cached = previous.associateBy { it.id }
                val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val visible = pm.queryIntentActivities(launcher, 0).mapTo(HashSet()) { it.activityInfo.packageName }
                val installed = pm.getInstalledApplications(0).filterNot { it.packageName == context.packageName }
                // Read labels in bounded batches. No icon decoding on the list's critical path.
                val apps = installed.chunked((installed.size / 3).coerceAtLeast(1)).map { batch ->
                    async {
                        batch.map { info ->
                            ensureActive()
                            cached[info.packageName]?.takeIf {
                                it.info.sourceDir == info.sourceDir && it.info.labelRes == info.labelRes &&
                                    it.info.icon == info.icon && it.info.nonLocalizedLabel == info.nonLocalizedLabel
                            } ?: AppEntry(info, runCatching { info.loadLabel(pm).toString() }
                                .getOrDefault(info.packageName))
                        }
                    }
                }.awaitAll().flatten()
                apps.sortedWith(compareBy<AppEntry>({
                    when {
                        it.info.icon == 0 || it.info.icon == android.R.drawable.sym_def_app_icon -> 2
                        it.id !in visible && it.info.flags and ApplicationInfo.FLAG_SYSTEM != 0 -> 1
                        else -> 0
                    }
                }, { it.sortName }, { it.id }))
            }
            locale = language
            failed = false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = entries == null
        }
    }

    fun cached(entry: AppEntry, px: Int): ImageBitmap? = icons.get(entry to px)

    suspend fun icon(entry: AppEntry, px: Int): ImageBitmap? = cached(entry,px) ?: withContext(Dispatchers.IO) {
        runCatching { thumbnail(entry.info.loadIcon(pm),px).asImageBitmap() }
            .getOrNull()?.also { icons.put(entry to px,it) }
    }
}

private fun orderedApps(matches: List<AppEntry>, selection: List<String>): List<AppEntry> {
    if (selection.isEmpty()) return matches
    val remaining = matches.associateByTo(LinkedHashMap()) { it.id }
    return buildList(matches.size) {
        for (id in selection) remaining.remove(id)?.let { add(it) }
        addAll(remaining.values)
    }
}

@Composable
private fun AppIcon(entry: AppEntry, catalog: AppCatalog) {
    val px = with(LocalDensity.current) { 40.dp.roundToPx() }
    val icon by produceState(catalog.cached(entry,px), entry, px) {
        value = catalog.icon(entry,px)
    }
    Box(Modifier.size(40.dp), contentAlignment=Alignment.Center) {
        icon?.let { Image(it,null,Modifier.fillMaxSize()) }
            ?: Text(entry.label.take(1),color=Colors.current.accent)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppExclusions(s: Screen, catalog: AppCatalog, initial: List<String>, dismiss: ()->Unit, save: (List<String>)->Unit) {
    val p = Colors.current
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded=true)
    val scope = rememberCoroutineScope()
    val scroll = rememberLazyListState()
    var query by rememberSaveable { mutableStateOf("") }
    var selected by rememberSaveable { mutableStateOf(ArrayList(initial.distinct())) }
    val entries = catalog.entries
    val matches = remember(entries,query) {
        val needle = query.trim()
        if (needle.isEmpty()) return@remember entries.orEmpty()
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
        // A newly pinned item inserts one row above the viewport. Keep the
        // preceding visible rows fixed. Never follow a moving row by its key.
        val target = when {
            first == 0 && offset == 0 -> 0
            on -> (first + 1).coerceAtMost(rows.lastIndex)
            else -> first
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
            Note(s.t("Выбранные приложения работают напрямую. Любую автоматическую отметку можно снять.","Selected apps connect directly. You can uncheck any automatic selection."))
            OutlinedTextField(query,{ query=it; scroll.requestScrollToItem(0) },
                Modifier.fillMaxWidth().padding(vertical=12.dp),singleLine=true,shape=RoundedCornerShape(16.dp),
                placeholder={Text(s.t("Название или пакет","App name or package"))},
                trailingIcon={ if(query.isNotEmpty()) TextButton(onClick={query=""; scroll.requestScrollToItem(0)}) { Text("×",fontSize=22.sp) } })
            Box(Modifier.weight(1f).fillMaxWidth(),contentAlignment=Alignment.Center) {
                when {
                    catalog.failed -> Note(s.t("Не удалось загрузить приложения","Could not load apps"))
                    entries==null -> CircularProgressIndicator()
                    rows.isEmpty() -> Note(s.t("Ничего не найдено","No matches"))
                    else -> LazyColumn(Modifier.fillMaxSize(),state=scroll) {
                        // Position keys belong to the viewport. Scope all row state to the app.
                        items(rows) { app ->
                            key(app) {
                                val checked=app.id in checkedIds
                                val tint by animateColorAsState(if(checked)p.accent.copy(.10f) else Color.Transparent,label="selected")
                                Row(Modifier.fillMaxWidth()
                                    .background(tint,RoundedCornerShape(14.dp))
                                    .toggleable(checked,role=Role.Checkbox) { on -> toggle(app.id,on) }
                                    .padding(start=10.dp,end=12.dp,top=10.dp,bottom=10.dp),
                                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                                    AppIcon(app,catalog)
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
            }
            Action(s.t("Готово","Done") + if(selected.isNotEmpty()) " · ${selected.size}" else "",{
                scope.launch { sheet.hide(); save(selected) }
            },Modifier.fillMaxWidth().padding(vertical=12.dp),primary=true)
        }
    }
}
