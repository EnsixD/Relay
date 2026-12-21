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
    private SharedPreferences disk;
    private JSONObject proxy,prefs;
    private String profile;
    private Routes routes;
    private volatile LocalProxy local;
    private int port;
    private String secret;
    static JSONObject parse(String input,String scheme)throws Exception{
        String raw=input.trim();
        if(raw.length()>2048||raw.matches("(?s).*\\p{Cntrl}.*"))throw new IllegalArgumentException();
        int prefix=raw.indexOf("://");
        if(prefix>=0){scheme=raw.substring(0,prefix).toLowerCase(Locale.ROOT);raw=raw.substring(prefix+3);}
        if(scheme.equals("socks5h"))scheme="socks5";
        if(!Arrays.asList("http","https","socks5").contains(scheme))throw new IllegalArgumentException();
        String cert=null,pin=null;
        int pinPos=raw.lastIndexOf("#pin=");
        if(pinPos>=0){
            pin=raw.substring(pinPos+5);
            if(!"https".equals(scheme)||!pin.matches("[A-Za-z0-9_-]{43}"))throw new IllegalArgumentException();
            raw=raw.substring(0,pinPos);
        }
        int split=raw.lastIndexOf("#relay-cert=");
        if(split>=0){
            if(!"https".equals(scheme))throw new IllegalArgumentException();
            cert=raw.substring(split+"#relay-cert=".length());
            if(!cert.matches("[A-Za-z0-9_-]+"))throw new IllegalArgumentException();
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
    void load(Context c)throws Exception{
        if(disk!=null)return;
        SharedPreferences store=c.getSharedPreferences("relay",Context.MODE_PRIVATE);
        prefs=new JSONObject(store.getString("prefs","{\"auto\":false,\"priority\":true,\"bypass\":true,\"selective\":false,\"direct\":\"\",\"force\":\"\"}"));
        profile=store.getString("profile","");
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
    }
    private void save(JSONObject p,int socketPort)throws Exception{
        JSONObject data=new JSONObject().put("proxy",p).put("port",socketPort).put("secret",secret);
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE,key());
        byte[] encrypted=cipher.doFinal(data.toString().getBytes(StandardCharsets.UTF_8));
        if(!disk.edit().putString("iv",Base64.getEncoder().encodeToString(cipher.getIV())).putString("encrypted",Base64.getEncoder().encodeToString(encrypted)).commit())throw new IllegalStateException();
    }
    void configure(Context c,JSONObject req,Routes.Progress progress)throws Exception{
        String next=req.optString("profile","");
        if(next.equals("remove"))next="";
        else if(next.isEmpty())next=profile;
        JSONObject candidate=new JSONObject();
        for(String k:new String[]{"auto","priority","bypass","selective","direct","force"})candidate.put(k,req.get(k));
        Routes parsed=new Routes(c,candidate,next,progress);
        candidate.put("profile",parsed.summary);
        if(!disk.edit().putString("prefs",candidate.toString()).putString("profile",next).commit())throw new IllegalStateException();
        routes=parsed;profile=next;prefs=candidate;
        if(local!=null)local.configure(proxy,routes);
        if(!telegram())c.stopService(new Intent(c,ProxyService.class));
    }
    boolean telegram(){return prefs.optBoolean("auto");}
    String telegramUrl(){return "tg://socks?server=127.0.0.1&port="+port+"&user=relay&pass="+secret;}
    boolean paused(){return disk!=null&&disk.getBoolean("paused",false);}
    synchronized int ensure(Context c,Routes.Progress progress)throws Exception{
        if(proxy==null||paused())throw new IllegalStateException();
        if(routes==null)routes=new Routes(c,prefs,profile,progress);
        if(local==null)local=new LocalProxy(proxy,routes,port,secret);
        return local.port();
    }
    JSONObject check(Context c,JSONObject proposed,Routes.Progress progress)throws Exception{
        if(routes==null)routes=new Routes(c,prefs,profile,progress);
        long now=android.os.SystemClock.elapsedRealtime();
        String ip;
        if(proposed!=null){
            try(LocalProxy trial=new LocalProxy(proposed,routes,0,secret)){
                ip=trial.check();
                if(port==0)port=trial.port();
                save(proposed,port);
                disk.edit().putBoolean("paused",false).apply();
                proxy=proposed;
                if(local!=null)local.configure(proxy,routes);
            }
            ensure(c,progress);
        }else{
            ensure(c,progress);
            ip=local.check();
        }
        return new JSONObject().put("ip",ip).put("ms",android.os.SystemClock.elapsedRealtime()-now);
    }
    JSONObject reconnect(Context c,Routes.Progress progress)throws Exception{
        if(proxy==null)throw new IllegalStateException();
        disk.edit().putBoolean("paused",false).apply();
        try{return check(c,null,progress);}
        catch(Exception e){disconnect(c);throw e;}
    }
    void disconnect(Context c){
        c.getSharedPreferences("relay",Context.MODE_PRIVATE).edit().putBoolean("paused",true).apply();
        stop();
        c.stopService(new Intent(c,ProxyService.class));
    }
    synchronized void stop(){
        if(local!=null)local.close();
        local=null;
    }
    void forget(Context c){
        c.stopService(new Intent(c,ProxyService.class));stop();
        disk.edit().remove("encrypted").remove("iv").remove("paused").commit();
        secret=UUID.randomUUID().toString();proxy=null;port=0;
    }
    JSONObject state(JSONObject result)throws Exception{
        if(proxy!=null)result.put("proxy",new JSONObject(proxy,new String[]{"scheme","server","server_port"}));
        return result.put("prefs",prefs).put("port",port).put("paused",paused()).put("running",local!=null);
    }
}
