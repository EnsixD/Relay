package ru.relay.app;

import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.*;
import android.webkit.*;
import android.view.*;
import android.widget.FrameLayout;
import android.animation.ValueAnimator;
import androidx.webkit.*;
import java.util.concurrent.*;
import java.nio.charset.StandardCharsets;
import java.io.*;
import org.json.*;

public class MainActivity extends Activity {
    private static final String HOME="file:///android_asset/index.html";
    private static final String[][] SERVICES={
        {"openai","ChatGPT","chatgpt.com","com.openai.chatgpt"},
        {"anthropic","Claude","claude.ai","com.anthropic.claude"},
        {"gemini","Gemini","gemini.google.com","com.google.android.apps.bard"},
        {"telegram","Telegram","web.telegram.org","org.telegram.messenger"},
        {"discord","Discord","discord.com/app","com.discord"},
        {"youtube","YouTube","www.youtube.com","com.google.android.youtube"},
        {"instagram","Instagram","www.instagram.com","com.instagram.android"},
        {"perplexity","Perplexity","www.perplexity.ai","ai.perplexity.app.android"},
        {"grok","Grok","grok.com","ai.x.grok"},
        {"deepseek","DeepSeek","chat.deepseek.com","com.deepseek.chat"},
        {"x","X","x.com","com.twitter.android"},
        {"reddit","Reddit","www.reddit.com","com.reddit.frontpage"}
    };
    private static final ExecutorService queue=Executors.newSingleThreadExecutor();
    private final Engine engine=Engine.instance;
    private WebView ui;
    private boolean ready;
    private LaunchView intro;
    private volatile boolean landing;
    private int fileRequest=-1;
    private final BroadcastReceiver receiver=new BroadcastReceiver(){
        @Override public void onReceive(Context context,Intent intent){refresh();}
    };
    @Override public void onCreate(Bundle b){
        super.onCreate(b);
        if(Build.VERSION.SDK_INT>=31)getSplashScreen().setOnExitAnimationListener(splash->{
            splash.remove();
            if(intro!=null)intro.start();
        });
        getWindow().getDecorView().setBackgroundColor(Color.rgb(32,38,41));
        ui=new WebView(this);ui.setBackgroundColor(Color.rgb(32,38,41));
        WebSettings settings=ui.getSettings();
        settings.setJavaScriptEnabled(true);settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);settings.setAllowContentAccess(false);settings.setBlockNetworkLoads(true);
        settings.setAllowFileAccessFromFileURLs(false);settings.setAllowUniversalAccessFromFileURLs(false);
        ui.setWebViewClient(new WebViewClient(){
            @Override public boolean shouldOverrideUrlLoading(WebView w,WebResourceRequest req){return true;}
            @Override public void onPageFinished(WebView w,String url){ready=HOME.equals(url);
                if(ready&&intro!=null)w.postVisualStateCallback(1,new WebView.VisualStateCallback(){
                    @Override public void onComplete(long id){if(intro!=null)intro.contentReady();}
                });}
        });
        ui.addJavascriptInterface(new Bridge(),"Native");
        ui.setVerticalScrollBarEnabled(false);
        ui.setHorizontalScrollBarEnabled(false);
        FrameLayout root=new FrameLayout(this);
        root.addView(ui);
        if(b==null&&ValueAnimator.areAnimatorsEnabled()){
            ui.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            landing=true;
            intro=new LaunchView(this,ui,getPreferences(MODE_PRIVATE).getBoolean("light",false));
            root.addView(intro);
            intro.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener(){
                public void onViewAttachedToWindow(View v){}
                public void onViewDetachedFromWindow(View v){intro=null;landing=false;}
            });
        }
        setContentView(root);
        ui.loadUrl(HOME);
        IntentFilter filter=new IntentFilter(Intent.ACTION_PACKAGE_ADDED);
        filter.addAction(Intent.ACTION_PACKAGE_REMOVED);filter.addAction(Intent.ACTION_PACKAGE_REPLACED);filter.addDataScheme("package");
        if(Build.VERSION.SDK_INT>=33)registerReceiver(receiver,filter,Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(receiver,filter);
    }
    @Override public void onWindowFocusChanged(boolean focused){
        super.onWindowFocusChanged(focused);
        if(focused&&intro!=null)intro.postOnAnimation(intro::start);
    }
    void refresh(){if(ready)js("window.wakeRelay?.()");}
    @Override protected void onResume(){super.onResume();ui.onResume();refresh();}
    @Override protected void onPause(){ui.onPause();super.onPause();}
    @Override protected void onDestroy(){
        unregisterReceiver(receiver);
        ui.removeJavascriptInterface("Native");ui.destroy();super.onDestroy();
    }
    @Override public void onBackPressed(){if(ready)js("window.backRelay()");else super.onBackPressed();}
    void js(String code){
        runOnUiThread(()->{if(!isDestroyed()&&HOME.equals(ui.getUrl()))ui.evaluateJavascript(code,null);});
    }
    void finishRPC(int id,JSONObject answer){js("window.resultRelay("+id+","+answer.toString()+")");}
    void error(int id,String text){js("window.resultRelay("+id+",{error:"+JSONObject.quote(text)+"})");}
    private void progress(String label,int done,int total){
        js("window.progressRelay({progress:"+JSONObject.quote(label)+",done:"+done+",total:"+Math.max(0,total)+"})");
    }
    class Bridge {
        @JavascriptInterface public boolean landing(){return landing;}
        @JavascriptInterface public void destination(float x,float y,float size,float width){
            runOnUiThread(()->{if(intro!=null)intro.setDestination(x,y,size,width);});
        }
        @JavascriptInterface public void send(int id,String payload){queue.execute(()->handle(id,payload));}
        @JavascriptInterface public void background(){runOnUiThread(()->moveTaskToBack(true));}
        @JavascriptInterface public void appearance(boolean light){
            runOnUiThread(()->{
                getPreferences(MODE_PRIVATE).edit().putBoolean("light",light).apply();
                int color=light?Color.rgb(240,245,242):Color.rgb(32,38,41);
                getWindow().setStatusBarColor(color);getWindow().setNavigationBarColor(color);
                getWindow().getDecorView().setSystemUiVisibility(light?View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR|View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR:0);
            });
        }
    }
    Intent launcher(String[] s){
        Intent i=getPackageManager().getLaunchIntentForPackage(s[3]);
        if(i==null&&s[0].equals("telegram"))i=getPackageManager().getLaunchIntentForPackage("org.telegram.messenger.web");
        return i;
    }
    JSONObject state(JSONObject result)throws Exception{
        JSONArray list=new JSONArray();
        for(String[] s:SERVICES){
            list.put(new JSONObject().put("key","app-"+s[0]).put("web",s[0]).put("name",s[1]).put("found",launcher(s)!=null).put("group","apps"));
            list.put(new JSONObject().put("key",s[0]).put("name",s[1]).put("found",true).put("sub",s[2]).put("group","web"));
        }
        return engine.state(result.put("items",list));
    }
    private void handle(int id,String payload){
        String action="";boolean ru=false;
        try{
            JSONObject req=new JSONObject(payload);
            action=req.getString("action");ru=req.optBoolean("ru");
            String key=req.optString("key");
            engine.load(this);
            JSONObject result=new JSONObject();
            switch(action){
                case "choose":
                    runOnUiThread(()->{
                        try{
                            fileRequest=id;
                            startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE),102);
                        }catch(Exception e){finishRPC(id,new JSONObject());}
                    });return;
                case "install":
                    for(String[] s:SERVICES)if(key.equals("app-"+s[0])){
                        Intent store=new Intent(Intent.ACTION_VIEW,Uri.parse("https://play.google.com/store/apps/details?id="+s[3]));
                        try{startActivity(store.setPackage("com.android.vending"));}
                        catch(ActivityNotFoundException e){startActivity(store.setPackage(null));}
                        finishRPC(id,result.put("ok",true));return;
                    }
                    throw new IllegalArgumentException();
                case "preferences":engine.configure(this,req,this::progress);break;
                case "forget":engine.forget(this);break;
                case "save":
                    JSONObject proposed=Engine.parse(req.getString("value"),req.getString("scheme"));
                    result=engine.check(this,proposed,this::progress);break;
                case "check":result=engine.check(this,null,this::progress);break;
                case "open":
                    boolean opened=false;
                    for(String[] s:SERVICES){
                        if(key.equals("app-"+s[0])){
                            Intent i=launcher(s);
                            if(i==null)throw new ActivityNotFoundException();
                            if(s[0].equals("telegram")&&engine.telegram()){
                                engine.ensure(this,this::progress);
                                if(Build.VERSION.SDK_INT>=33&&checkSelfPermission("android.permission.POST_NOTIFICATIONS")!=PackageManager.PERMISSION_GRANTED)
                                    runOnUiThread(()->requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"},88));
                                startForegroundService(new Intent(this,ProxyService.class).putExtra("ru",ru));
                                i=new Intent(Intent.ACTION_VIEW,Uri.parse(engine.telegramUrl())).setPackage(i.getComponent().getPackageName());
                            }
                            startActivity(i);opened=true;break;
                        }
                        if(s[0].equals(key)){browse("https://"+s[2],ru);opened=true;break;}
                    }
                    if(key.equals("custom")){browse(req.getString("url"),ru);opened=true;}
                    if(!opened)throw new IllegalArgumentException();
                    break;
                case "state":break;
                default:throw new IllegalArgumentException();
            }
            finishRPC(id,state(result));
        }catch(Exception e){
            String msg=ru?"Действие недоступно. Проверьте настройки.":"Action unavailable. Check your settings.";
            if(action.equals("check")||action.equals("save"))msg=ru?"Проверьте адрес, протокол и пароль. ipify не подтвердил подключение.":"Check the address, protocol and password. ipify could not verify the connection.";
            if(action.equals("preferences"))msg=ru?"Проверьте домены, профиль и доступ к базам Geo.":"Check domains, the profile and access to Geo databases.";
            if(action.equals("open"))msg=ru?"Не удалось открыть. Проверьте приложение, адрес или прокси.":"Could not open. Check the app, URL or proxy.";
            error(id,msg);
        }
    }
    void browse(String url,boolean ru)throws Exception{
        Uri u=Uri.parse(url);
        if(!"https".equals(u.getScheme())||u.getHost()==null||u.getUserInfo()!=null)throw new IllegalArgumentException();
        int port=engine.ensure(this,this::progress);
        startActivity(new Intent(this,Browser.class).putExtra("url",url).putExtra("port",port).putExtra("ru",ru));
    }
    @Override protected void onActivityResult(int request,int result,Intent intent){
        super.onActivityResult(request,result,intent);
        if(request!=102)return;
        int id=fileRequest;fileRequest=-1;
        if(result!=RESULT_OK||intent==null){finishRPC(id,new JSONObject());return;}
        queue.execute(()->{
            try(InputStream in=getContentResolver().openInputStream(intent.getData())){
                String text=new String(Routes.read(in,1000000,null,"",0),StandardCharsets.UTF_8);
                finishRPC(id,new JSONObject().put("value",text));
            }catch(Exception e){finishRPC(id,new JSONObject());}
        });
    }
}
