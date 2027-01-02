package ru.relay.app;

import android.content.*;
import android.security.keystore.*;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;
import java.net.*;
import java.util.*;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import org.json.*;

final class Engine {
    static final Engine instance=new Engine();
    static final String ALIAS="relay.connection";
    private volatile SharedPreferences disk;
    private volatile JSONObject proxy,prefs;
    private volatile Routes routes;
    private GeoRules geo;
    private volatile LocalProxy local;
    private LocalProxy cachedHttp;
    private volatile LocalProxy checking;
    private volatile int port;
    private volatile String lastIp="";
    private volatile long lastMs;
    private String secret;
    synchronized void abortCheck(){
        LocalProxy c=checking;
        checking=null;
        if(c!=null)c.abortCheck();
    }
    static JSONObject parse(String input,String scheme)throws Exception{
        String raw=ProxyLink.expand(input.trim());
        if(raw.length()>2048||raw.matches("(?s).*\\p{Cntrl}.*"))throw new IllegalArgumentException();
        int prefix=raw.indexOf("://");
        if(prefix>=0){scheme=raw.substring(0,prefix).toLowerCase(Locale.ROOT);raw=raw.substring(prefix+3);}
        if(scheme.equals("socks5h"))scheme="socks5";
        if(!Arrays.asList("http","https","socks5").contains(scheme))throw new IllegalArgumentException();
        String cert=null,pin=null;
        int pinPos=raw.lastIndexOf("#pin=");
        if(pinPos>=0){
            pin=raw.substring(pinPos+5);
            if(!"https".equals(scheme)||!pin.matches("[A-Za-z0-9_-]{43}")||
                    !Base64.getUrlEncoder().withoutPadding().encodeToString(Base64.getUrlDecoder().decode(pin)).equals(pin))
                throw new IllegalArgumentException();
            raw=raw.substring(0,pinPos);
        }
        int split=raw.lastIndexOf("#relay-cert=");
        if(split>=0){
            if(!"https".equals(scheme)||pin!=null)throw new IllegalArgumentException();
            cert=raw.substring(split+"#relay-cert=".length());
            if(!cert.matches("[A-Za-z0-9_-]+"))throw new IllegalArgumentException();
            java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(
                new java.io.ByteArrayInputStream(Base64.getUrlDecoder().decode(cert)));
            raw=raw.substring(0,split);
        }
        String user="",password="";
        String[] parts=raw.split(":",4);
        if(parts.length==4&&parts[1].matches("[0-9]+")&&!raw.startsWith("[")&&!parts[2].contains("@")){
            raw=parts[0]+":"+parts[1];user=parts[2];password=parts[3];
        }else if(raw.contains("@")){
            int at=raw.lastIndexOf('@');
            String[] auth=raw.substring(0,at).replace("+","%2B").split(":",2);
            user=URLDecoder.decode(auth[0],"UTF-8");
            if(auth.length==2)password=URLDecoder.decode(auth[1],"UTF-8");
            raw=raw.substring(at+1);
        }
        URI u=new URI("http://"+raw);
        String host=u.getHost();
        if(host==null||u.getPort()<1||u.getPort()>65535||u.getUserInfo()!=null||u.getQuery()!=null||u.getFragment()!=null||
            !(u.getPath().isEmpty()||u.getPath().equals("/"))||user.isEmpty()&&!password.isEmpty())throw new IllegalArgumentException();
        if((user+password).matches("(?s).*\\p{Cntrl}.*")||
                ("socks5".equals(scheme)&&(user.getBytes(StandardCharsets.UTF_8).length>255||password.getBytes(StandardCharsets.UTF_8).length>255)))
            throw new IllegalArgumentException();
        if(host.startsWith("["))host=host.substring(1,host.length()-1);
        return new JSONObject().put("server",host).put("server_port",u.getPort()).put("scheme",scheme).put("username",user).put("password",password).put("cert",cert).put("pin",pin);
    }
    private SecretKey key()throws Exception{
        KeyStore store=KeyStore.getInstance("AndroidKeyStore");store.load(null);
        if(store.containsAlias(ALIAS))return (SecretKey)store.getKey(ALIAS,null);
        KeyGenerator g=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore");
        g.init(new KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return g.generateKey();
    }
    synchronized void load(Context c)throws Exception{
        if(disk!=null)return;
        SharedPreferences store=c.getSharedPreferences("relay",Context.MODE_PRIVATE);
        prefs=new JSONObject(store.getString("prefs","{\"auto\":true,\"system\":true,\"priority\":true,\"bypass\":true,\"selective\":false,\"direct\":\"\",\"force\":\"\"}"));
        if(!prefs.has("system"))prefs.put("system",true);
        secret=UUID.randomUUID().toString();
        if(store.contains("encrypted")){
            try{
                Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE,key(),new GCMParameterSpec(128,Base64.getDecoder().decode(store.getString("iv",""))));
                JSONObject data=new JSONObject(new String(cipher.doFinal(Base64.getDecoder().decode(store.getString("encrypted",""))),StandardCharsets.UTF_8));
                proxy=data.getJSONObject("proxy");port=data.getInt("port");secret=data.getString("secret");
            }catch(Exception e){proxy=null;port=0;}
        }
        disk=store;
        // A killed process may leave a global :port preference even though no
        // saved connection will be restarted (paused, deleted or unreadable).
        if(!wantsService()||!prefs.optBoolean("system"))SystemProxy.release(c);
        refreshExclusions(c);
    }

    private static List<String> packages(JSONArray values) {
        List<String> result = new ArrayList<>();
        if (values != null) for (int i=0; i<values.length(); i++) {
            String pkg=values.optString(i);
            if (!pkg.isEmpty()) result.add(pkg);
        }
        return result;
    }

    synchronized void refreshExclusions(Context c) {
        if(!ProxyVpnService.supported() || disk==null)return;
        try {
            Set<String> installed = new HashSet<>();
            Set<String> automatic = AppBypass.automatic(c,installed);
            Set<String> known = disk.getStringSet("seenAutomatic",Collections.emptySet());
            Set<String> missing = disk.getStringSet("missingExclusions",Collections.emptySet());
            List<String> chosen = packages(prefs.optJSONArray("excluded"));
            chosen.remove(c.getPackageName());
            boolean migrate = !disk.getBoolean("appDefaultsV2",false);
            Exclusions next = new Exclusions(chosen,missing,known,installed,automatic,migrate);
            if (!migrate && next.active.equals(packages(prefs.optJSONArray("excluded"))) &&
                next.seen.equals(known) && next.dormant.equals(missing)) return;
            JSONObject updated=new JSONObject(prefs.toString());
            updated.put("excluded",new JSONArray(next.active));
            if(disk.edit().putString("prefs",updated.toString()).putStringSet("seenAutomatic",next.seen)
                    .putStringSet("missingExclusions",next.dormant).putBoolean("appDefaultsV2",true).commit()){
                prefs=updated;
                if(local!=null)syncSystem(c);
            }
        } catch(JSONException | RuntimeException ignored) { /* Keep saved rules if discovery fails. */ }
    }
    private void save(JSONObject p,int socketPort)throws Exception{
        JSONObject data=new JSONObject().put("proxy",p).put("port",socketPort).put("secret",secret);
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE,key());
        byte[] encrypted=cipher.doFinal(data.toString().getBytes(StandardCharsets.UTF_8));
        if(!disk.edit().putString("iv",Base64.getEncoder().encodeToString(cipher.getIV())).putString("encrypted",Base64.getEncoder().encodeToString(encrypted)).commit())throw new IllegalStateException();
    }
    private Routes loadRoutes(Context c, JSONObject prefs) throws Exception {
        if (geo == null) {
            try (var index = c.getAssets().open("routing.bin")) {
                geo = new GeoRules(index);
            }
        }
        try (var names = c.getAssets().open("direct-domains.json");
             var local = c.getAssets().open("local-hosts.txt")) {
            JSONArray list = new JSONArray(new String(Routes.read(names, 1000000), StandardCharsets.UTF_8));
            List<String> domains = new ArrayList<>();
            for (int i = 0; i < list.length(); i++) domains.add(list.getString(i));
            return new Routes(domains, new String(Routes.read(local, 4096), StandardCharsets.US_ASCII),
                    prefs.optString("direct"), geo);
        }
    }
    synchronized void configure(Context c,JSONObject req)throws Exception{
        JSONObject candidate=new JSONObject();
        for(String k:new String[]{"auto","direct"})candidate.put(k,req.get(k));
        List<String> edited = packages(req.getJSONArray("excluded"));
        if (req.has("previousExcluded")) edited = Exclusions.merge(edited,
            packages(req.getJSONArray("previousExcluded")),packages(prefs.optJSONArray("excluded")));
        candidate.put("excluded",new JSONArray(edited));
        candidate.put("system",req.optBoolean("system",prefs.optBoolean("system",true)));
        Routes parsed=loadRoutes(c,candidate);
        if(!candidate.optBoolean("system")&&!SystemProxy.release(c))throw new IllegalStateException("proxy-release");
        if(!disk.edit().putString("prefs",candidate.toString()).commit())throw new IllegalStateException();
        routes=parsed;prefs=candidate;
        LocalProxy active=local;
        if(active!=null)active.configure(proxy,routes);
        syncService(c);
    }
    boolean wantsService(){return proxy!=null&&!paused()&&(telegram()||prefs.optBoolean("system"));}
    boolean systemActive(Context c){
        return local!=null && !paused() && prefs.optBoolean("system") &&
                SystemProxy.active(c,port,prefs.optJSONArray("excluded"));
    }
    synchronized void syncSystem(Context c){
        if(local!=null&&wantsService()&&prefs.optBoolean("system"))
            SystemProxy.apply(c,local.port(),prefs.optJSONArray("excluded"));
        else SystemProxy.release(c);
    }
    synchronized void syncService(Context c){
        if(wantsService()){
            ProxyService.start(c);
            if(local!=null)syncSystem(c);
        }else{
            if(!SystemProxy.release(c))throw new IllegalStateException("proxy-release");
            c.stopService(new Intent(c,ProxyService.class));
        }
    }
    String link(boolean compact)throws Exception{
        JSONObject p=proxy;
        if(p==null)throw new IllegalStateException();
        return ProxyLink.export(p.getString("scheme"),p.getString("server"),p.getInt("server_port"),
                p.optString("username"),p.optString("password"),p.optString("cert"),p.optString("pin"),compact);
    }
    boolean telegram(){return prefs.optBoolean("auto");}
    String telegramUrl(){return "tg://socks?server=127.0.0.1&port="+port+"&user=relay&pass="+secret;}
    boolean paused(){return disk!=null&&disk.getBoolean("paused",false);}
    synchronized int ensure(Context c)throws Exception{
        if(proxy==null||paused())throw new IllegalStateException();
        if(routes==null)routes=loadRoutes(c,prefs);
        if(local==null){
            closeCachedHttp();
            try{local=new LocalProxy(proxy,routes,port,secret,c.getApplicationInfo().nativeLibraryDir);}
            catch(BindException occupied){
                if(!SystemProxy.release(c))throw new IllegalStateException("proxy-release");
                LocalProxy fresh=new LocalProxy(proxy,routes,0,secret,c.getApplicationInfo().nativeLibraryDir);
                try{save(proxy,fresh.port());}catch(Exception failure){fresh.close();throw failure;}
                local=fresh;port=fresh.port();
            }
        }
        return local.port();
    }
    JSONObject check(Context c,JSONObject proposed)throws Exception{
        LocalProxy target;
        synchronized(this){
            if(checking!=null)throw new IllegalStateException("busy");
            if(routes==null)routes=loadRoutes(c,prefs);
            if(proposed==null){
                ensure(c);
                syncService(c);
                target=local;
            }else{
                target=new LocalProxy(proposed,routes,0,secret,c.getApplicationInfo().nativeLibraryDir);
            }
            checking=target;
        }
        try{
            LocalProxy.CheckResult res=target.check();
            synchronized(this){
                // A notification disconnect or cancelled import wins over a late probe.
                if(checking!=target)throw new java.io.InterruptedIOException("cancelled");
                if(proposed!=null){
                    int nextPort=port==0?target.port():port;
                    save(proposed,nextPort);
                    port=nextPort;
                    disk.edit().putBoolean("paused",false).apply();
                    proxy=proposed;
                    if(local==null&&nextPort==target.port())local=target;
                    ensure(c);
                    local.configure(proxy,routes);
                    local.takeWarmCore(target);
                    syncService(c);
                }
                lastIp=res.ip;
                lastMs=res.ms;
                return new JSONObject().put("ip",res.ip).put("ms",res.ms);
            }
        }finally{
            synchronized(this){
                if(checking==target)checking=null;
                if(proposed!=null&&local!=target)target.close();
            }
        }
    }
    JSONObject reconnect(Context c)throws Exception{
        if(proxy==null)throw new IllegalStateException();
        disk.edit().putBoolean("paused",false).apply();
        try{return check(c,null);}
        catch(Exception e){disconnect(c,false);throw e;}
    }
    void disconnect(Context c){disconnect(c,true);}
    private synchronized void disconnect(Context c,boolean manual){
        if(paused()&&local==null&&cachedHttp!=null)return;
        boolean keepHttp=manual&&systemActive(c);
        if(!SystemProxy.release(c))throw new IllegalStateException("proxy-release");
        keepHttp=keepHttp&&SystemProxy.isDirect(c,port);
        if(!disk.edit().putBoolean("paused",true).commit())throw new IllegalStateException("pause");
        stop();
        if(keepHttp){
            // While the app process lives, handle cached browser addresses
            // without a foreground service, upstream profile or VPN interface.
            try{cachedHttp=LocalProxy.forCachedHttp(port);}
            catch(java.io.IOException unavailable){/* Android has already restored the system proxy. */}
        }
        c.stopService(new Intent(c,ProxyService.class));
    }
    private void closeCachedHttp(){
        if(cachedHttp!=null)cachedHttp.close();
        cachedHttp=null;
    }
    void networkChanged(Context c){
        LocalProxy current=local;
        if(current!=null)current.networkChanged();
        ProxyVpnService.refreshUnderlying();
        if(c!=null&&local!=null&&wantsService()&&prefs.optBoolean("system"))syncSystem(c);
    }
    synchronized void stop(){
        abortCheck();
        closeCachedHttp();
        if(local!=null)local.close();
        local=null;
        lastIp="";
        lastMs=0;
    }
    synchronized void forget(Context c){
        if(!SystemProxy.release(c))throw new IllegalStateException("proxy-release");
        c.stopService(new Intent(c,ProxyService.class));stop();
        disk.edit().remove("encrypted").remove("iv").remove("paused").commit();
        secret=UUID.randomUUID().toString();proxy=null;port=0;
    }
    synchronized JSONObject state(Context c,JSONObject result)throws Exception{
        result.put("permitted",SystemProxy.permitted(c)).put("systemActive",systemActive(c))
              .put("vpnSupported",ProxyVpnService.supported()).put("vpnPrepared",ProxyVpnService.prepared(c))
              .put("vpnActive",local!=null&&ProxyVpnService.isActive(port))
              .put("packageName",c.getPackageName())
              .put("lastIp",lastIp).put("lastMs",lastMs);
        if(proxy!=null)result.put("proxy",new JSONObject(proxy,new String[]{"scheme","server","server_port"}));
        return result.put("prefs",prefs).put("port",port).put("paused",paused()).put("running",local!=null);
    }
}
