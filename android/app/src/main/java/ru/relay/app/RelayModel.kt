package ru.relay.app

import android.app.Application
import android.content.*
import android.net.Uri
import android.os.SystemClock
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONObject
import java.net.ProtocolException
import java.util.Locale
import javax.net.ssl.SSLException

data class Service(val title: String, val url: String, val pkg: String, val icon: Int)
val services = listOf(
    Service("ChatGPT","chatgpt.com","com.openai.chatgpt",R.drawable.logo_openai),
    Service("Claude","claude.ai","com.anthropic.claude",R.drawable.logo_anthropic),
    Service("Gemini","gemini.google.com","com.google.android.apps.bard",R.drawable.logo_gemini),
    Service("Telegram","web.telegram.org","org.telegram.messenger",R.drawable.logo_telegram),
    Service("Discord","discord.com/app","com.discord",R.drawable.logo_discord),
    Service("YouTube","www.youtube.com","com.google.android.youtube",R.drawable.logo_youtube),
    Service("Instagram","www.instagram.com","com.instagram.android",R.drawable.logo_instagram),
    Service("Facebook","www.facebook.com","com.facebook.katana",R.drawable.logo_facebook),
    Service("Messenger","www.messenger.com","com.facebook.orca",R.drawable.logo_messenger),
    Service("Perplexity","www.perplexity.ai","ai.perplexity.app.android",R.drawable.logo_perplexity),
    Service("Grok","grok.com","ai.x.grok",R.drawable.logo_grok),
    Service("DeepSeek","chat.deepseek.com","com.deepseek.chat",R.drawable.logo_deepseek),
    Service("X","x.com","com.twitter.android",R.drawable.logo_x),
    Service("Reddit","www.reddit.com","com.reddit.frontpage",R.drawable.logo_reddit)
)

data class Rules(val system: Boolean = true, val telegram: Boolean = true,
    val direct: String = "", val excluded: List<String> = emptyList()) {
    fun json() = JSONObject().put("system",system).put("auto",telegram)
        .put("direct",direct).put("excluded",org.json.JSONArray(excluded))
}

data class Screen(
    val ru: Boolean, val light: Boolean, val ready: Boolean = false,
    val name: String = "", val address: String = "", val scheme: String = "http", val port: Int = 0,
    val startedAt: Long = 0, val running: Boolean = false, val paused: Boolean = false, val permitted: Boolean = false,
    val active: Boolean = false, val vpnSupported: Boolean = false, val vpnPrepared: Boolean = false,
    val vpnActive: Boolean = false, val busy: Boolean = false, val details: String = "",
    val error: String = "", val rules: Rules = Rules(),
    val accent: Int = 0, val installed: Map<String,String> = emptyMap(),
    val launcherIcons: Map<String,ImageBitmap> = emptyMap()
) {
    fun t(ruText: String,enText: String) = if (ru) ruText else enText
    val hasProxy get() = address.isNotBlank()
}

class RelayModel(private val app: Application) : AndroidViewModel(app) {
    internal val catalog = AppCatalog(app)
    private val engine = Engine.instance
    private val ui = app.getSharedPreferences("appearance",Context.MODE_PRIVATE)
    private val state = MutableStateFlow(Screen(ui.getBoolean("ru",Locale.getDefault().language=="ru"),ui.getBoolean("light",false),
        accent=ui.getInt("accent",0).coerceIn(ru.relay.design.relayAccents.indices)))
    val screen = state.asStateFlow()
    private val current get() = state.value
    // Pulling down the notification shade need not pause the activity. Observe
    // service-side disconnects even when Android never calls onResume again.
    private val connection = app.getSharedPreferences("relay",Context.MODE_PRIVATE)
    private val connectionChanged = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        if (key == "paused" && prefs.getBoolean("paused",false) && current.ready) {
            viewModelScope.launch(Dispatchers.IO) { snapshot() }
        }
    }
    override fun onCleared() {
        connection.unregisterOnSharedPreferenceChangeListener(connectionChanged)
        super.onCleared()
    }
    init {
        connection.registerOnSharedPreferenceChangeListener(connectionChanged)
        viewModelScope.launch {
            val snap = withContext(Dispatchers.IO) {
                engine.load(app)
                snapshot()
            }
            launch(Dispatchers.IO) { refreshInstalled() }
            if(snap.hasProxy && !snap.paused && !snap.running) {
                perform(timeoutMs=25_000L) { engine.check(app,null) }
            }
        }
    }

    fun appearance(ru: Boolean = current.ru,light: Boolean = current.light,accent: Int = current.accent) {
        ui.edit().putBoolean("ru",ru).putBoolean("light",light).putInt("accent",accent).apply()
        state.update { it.copy(ru=ru,light=light,accent=accent) }
    }
    // Called on Dispatchers.IO at startup and on return to Relay. Resolve launcher
    // aliases again so changes made by an app are reflected without a restart.
    @Synchronized private fun refreshInstalled() {
        val now = SystemClock.elapsedRealtime()
        if(lastIconScan != 0L && now-lastIconScan < 3000L) return
        val pm=app.packageManager
        val px=(40 * app.resources.displayMetrics.density + .5f).toInt()
        val installed=mutableMapOf<String,String>()
        val icons=mutableMapOf<String,ImageBitmap>()
        for(item in services) {
            val names=when(item.title) {
                "Telegram" -> listOf(item.pkg,item.pkg+".web")
                "Facebook" -> listOf(item.pkg,"com.facebook.lite")
                "Messenger" -> listOf(item.pkg,"com.facebook.mlite")
                else -> listOf(item.pkg)
            }
            val component=names.firstNotNullOfOrNull { pm.getLaunchIntentForPackage(it)?.component } ?: continue
            installed[item.pkg]=component.packageName
            val bitmap=runCatching {
                val icon=runCatching { pm.getActivityIcon(component) }
                    .getOrElse { pm.getApplicationIcon(component.packageName) }
                launcherThumbnail(icon,px).asImageBitmap()
            }.getOrNull()
            if(bitmap!=null) icons[item.pkg]=bitmap
        }
        state.update { it.copy(installed=installed,launcherIcons=icons) }
        lastIconScan = now
    }
    private var lastIconScan = 0L
    private fun snapshot(): Screen {
        val result = engine.state(app,JSONObject())
        val p = result.getJSONObject("prefs")
        val proxy = result.optJSONObject("proxy")
        val apps = p.optJSONArray("excluded") ?: org.json.JSONArray()
        val lastIp = result.optString("lastIp")
        val lastMs = result.optLong("lastMs")
        val isRunning = result.optBoolean("running")
        val isPaused = result.optBoolean("paused")
        return state.updateAndGet { old ->
            val cachedDetails = if(isRunning && !isPaused && lastIp.isNotBlank())
                lastIp+" · "+lastMs+old.t(" мс"," ms") else old.details
            old.copy(ready=true,address=proxy?.let {
                val host = it.getString("server")
                (if(host.contains(':')) "[$host]" else host)+":"+it.getInt("server_port")
            }.orEmpty(),name=proxy?.let {
                ProxyLink.label(it.getString("scheme"),it.getString("server"),it.getInt("server_port"))
            }.orEmpty(),scheme=proxy?.getString("scheme")?:"http",
                port=result.optInt("port"),running=isRunning,
                startedAt=when {
                    !isRunning || isPaused -> 0L
                    old.startedAt != 0L && old.port == result.optInt("port") -> old.startedAt
                    else -> SystemClock.elapsedRealtime()
                },
                paused=isPaused,active=result.optBoolean("systemActive"),
                permitted=result.optBoolean("permitted"),
                vpnSupported=result.optBoolean("vpnSupported"),
                vpnPrepared=result.optBoolean("vpnPrepared"),
                vpnActive=result.optBoolean("vpnActive"),
                details=if(isPaused || !isRunning) "" else if(old.details.isNotBlank()) old.details else cachedDetails,
                rules=Rules(p.optBoolean("system",true),p.optBoolean("auto",true),
                    p.optString("direct"), List(apps.length()) { apps.getString(it) }))
        }
    }
    fun resume() {
        if(!current.ready || current.busy) return
        viewModelScope.launch(Dispatchers.IO) {
            launch { refreshInstalled() }
            engine.refreshExclusions(app)
            if(!current.busy) {
                var latest=snapshot()
                if(latest.running && !latest.paused && latest.rules.system && !latest.active && SystemProxy.canApply(app, latest.rules.excluded.isNotEmpty())) {
                    engine.syncSystem(app)
                    val end = SystemClock.elapsedRealtime()+700
                    while(!latest.active && SystemClock.elapsedRealtime()<end) { delay(70); latest=snapshot() }
                }
                if(latest.paused) state.update { it.copy(details="") }
            }
        }
    }
    fun activateSystemProxy(onReady: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            val active = withContext(Dispatchers.IO) {
                engine.syncSystem(app)
                var latest = snapshot()
                val end = SystemClock.elapsedRealtime()+1200
                while(!latest.active && SystemClock.elapsedRealtime()<end) { delay(70); latest = snapshot() }
                latest.active
            }
            onReady(active)
        }
    }
    fun notice(message: String) { state.update { it.copy(error=message) } }
    private fun reason(e: Exception): String = with(current) {
        when {
            e.message=="proxy-release" -> t("Не удалось сбросить прокси Android. Проверьте разрешение ADB.","Cannot clear Android proxy. Check ADB permission.")
            e is ProtocolException -> t("Прокси отклонил логин или пароль.","Proxy authentication failed.")
            e is SSLException || e is java.security.GeneralSecurityException -> t("Ошибка TLS. Проверьте сертификат и отпечаток.","TLS error. Check the certificate and pin.")
            e is java.net.SocketTimeoutException -> t("Сервер не ответил вовремя.","Server timed out.")
            e is IllegalArgumentException || e is java.net.URISyntaxException || e is org.json.JSONException ->
                t("Проверьте адрес, порт и формат данных.","Check the address, port and input format.")
            e is ActivityNotFoundException -> t("Приложение не найдено.","App not found.")
            else -> t("Не удалось подключиться. Проверьте сеть и прокси.","Could not connect. Check the network and proxy.")
        }
    }
    private fun perform(done: () -> Unit = {}, timeoutMs: Long = 0L, job: () -> JSONObject?) {
        if(current.busy) return
        state.update { it.copy(busy=true,error="") }
        viewModelScope.launch {
            val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
            val watchdog = if(timeoutMs > 0L) launch(Dispatchers.IO) {
                delay(timeoutMs)
                timedOut.set(true)
                engine.abortCheck()
            } else null
            val result = runCatching { withContext(Dispatchers.IO) {
                val data = try { job() } finally { snapshot() }
                if(current.rules.system && SystemProxy.canApply(app, current.rules.excluded.isNotEmpty()) && current.running && !current.active) {
                    val end = SystemClock.elapsedRealtime()+1000
                    while(!current.active && SystemClock.elapsedRealtime()<end) { delay(70);snapshot() }
                }
                data
            } }
            watchdog?.cancel()
            val data = result.getOrNull()
            val failure = result.exceptionOrNull()
            if(failure is CancellationException) throw failure
            val err = when {
                timedOut.get() && failure != null -> current.t("Сервер не ответил вовремя.","Server timed out.")
                failure is Exception -> reason(failure)
                else -> ""
            }
            state.update { s -> s.copy(busy=false,
                details=when {
                    !s.running || s.paused -> ""
                    data?.has("ip")==true -> data.optString("ip")+" · "+data.optLong("ms")+s.t(" мс"," ms")
                    else -> s.details
                },error=err) }
            if(failure==null) done()
        }
    }
    fun cancelCheck() {
        viewModelScope.launch(Dispatchers.IO) { engine.abortCheck() }
    }
    fun check() = perform(timeoutMs=25_000L) { engine.check(app,null) }
    fun toggle() = perform(timeoutMs=if(current.paused) 25_000L else 0L) {
        if(current.paused) engine.reconnect(app)
        else { engine.disconnect(app);null }
    }
    fun forget(done: ()->Unit) = perform(done) {
        engine.forget(app)
        null
    }
    fun share(compact: Boolean,copy: Boolean) {
        try {
            val text=engine.link(compact)
            if(copy) {
                val clip=ClipData.newPlainText("Relay",text)
                clip.description.extras=android.os.PersistableBundle().apply {
                    putBoolean("android.content.extra.IS_SENSITIVE",true)
                }
                app.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                android.widget.Toast.makeText(app,current.t("Ссылка скопирована","Link copied")+" · "+text.length,android.widget.Toast.LENGTH_SHORT).show()
            } else {
                val send=Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,text)
                app.startActivity(Intent.createChooser(send,null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        } catch(e: Exception) {notice(reason(e))}
    }
    fun save(value: String,scheme: String,done: ()->Unit) = perform(done, timeoutMs=25_000L) {
        engine.check(app,Engine.parse(value,scheme))
    }
    fun apply(rules: Rules,done: ()->Unit) {
        val previous = current.rules.excluded
        perform(done) {
            engine.configure(app,rules.json().put("previousExcluded",org.json.JSONArray(previous)))
            null
        }
    }
    fun read(uri: Uri,done: (String)->Unit) {
        viewModelScope.launch {
            try {
                val contents = withContext(Dispatchers.IO) {
                    app.contentResolver.openInputStream(uri)!!.use { Routes.read(it,1000000).toString(Charsets.UTF_8) }
                }
                done(contents.trim())
            } catch(e: Exception) { notice(current.t("Не удалось прочитать файл.","Unable to read file.")) }
        }
    }

    fun open(item: Service?,web: Boolean,address: String = "") {
        val s=current
        val pkg=s.installed[item?.pkg]
        val install=!web && pkg==null
        val excluded=!web && pkg in s.rules.excluded
        val telegram=!excluded && !web && item?.title=="Telegram" && s.rules.telegram
        if(!install && !excluded && (web || telegram || s.rules.system) && (!s.running || s.paused)) {
            notice(s.t("Сначала подключите прокси.","Connect the proxy first."));return
        }
        try {
            val intent=when {
                install -> Intent(Intent.ACTION_VIEW,Uri.parse("https://play.google.com/store/apps/details?id="+item!!.pkg))
                telegram -> Intent(Intent.ACTION_VIEW,Uri.parse(engine.telegramUrl())).setPackage(pkg)
                web -> {
                    if(!s.rules.system || !engine.systemActive(app)){
                        notice(s.t("Включите прокси Android в настройках Relay.","Enable Android proxy in Relay settings."));return
                    }
                    val url=address.ifBlank { item!!.url }.trim()
                    val uri=Uri.parse(if(url.contains("://")) url else "https://$url")
                    require(uri.scheme=="https" && !uri.host.isNullOrBlank() && uri.userInfo==null)
                    val firefox=Intent(Intent.ACTION_VIEW,uri).setPackage("org.mozilla.firefox")
                    if(firefox.resolveActivity(app.packageManager)!=null) firefox
                    else Intent(Intent.ACTION_VIEW,uri).addCategory(Intent.CATEGORY_BROWSABLE)
                }
                else -> app.packageManager.getLaunchIntentForPackage(pkg!!) ?: throw ActivityNotFoundException()
            }
            app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch(e: Exception) { notice(reason(e)) }
    }
}
