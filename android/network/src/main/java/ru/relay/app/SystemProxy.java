package ru.relay.app;

import android.content.*;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.ProxyInfo;
import android.provider.Settings;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * Claim only an unused system proxy (via WRITE_SECURE_SETTINGS when granted),
 * or advertise 127.0.0.1:<port> via Android 10+ proxy-only VpnService (zero tunneling)
 * when ADB permission is not granted.
 */
final class SystemProxy {
    static boolean permitted(Context c){
        return c.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS")==PackageManager.PERMISSION_GRANTED;
    }
    static boolean canApply(Context c){
        return permitted(c)||ProxyVpnService.prepared(c);
    }
    private static SharedPreferences lease(Context c){
        return c.createDeviceProtectedStorageContext().getSharedPreferences("proxyLease",Context.MODE_PRIVATE);
    }
    private static String raw(Context c){
        return Settings.Global.getString(c.getContentResolver(),Settings.Global.HTTP_PROXY);
    }
    private static boolean empty(String value){
        return value==null||value.isEmpty()||value.equals(":0");
    }
    static boolean globalActive(Context c,int port){
        ProxyInfo info=c.getSystemService(ConnectivityManager.class).getDefaultProxy();
        return info!=null&&"127.0.0.1".equals(info.getHost())&&info.getPort()==port;
    }
    static boolean active(Context c,int port){
        return port>0&&(globalActive(c,port)||ProxyVpnService.isActive(port));
    }
    private static boolean isDeadLocalProxy(String value){
        if(value==null||!value.startsWith("127.0.0.1:"))return false;
        int port;
        try{port=Integer.parseInt(value.substring("127.0.0.1:".length()));}
        catch(NumberFormatException ignored){return false;}
        if(port<1||port>65535)return false;
        try(Socket probe=new Socket()){
            probe.connect(new InetSocketAddress("127.0.0.1",port),80);
            return false;
        }catch(Exception refused){
            return true;
        }
    }
    static synchronized boolean apply(Context c,int port,org.json.JSONArray excluded){
        if(port<=0)return false;
        java.util.ArrayList<String> apps=new java.util.ArrayList<>();
        if(excluded!=null)for(int i=0;i<excluded.length();i++)apps.add(excluded.optString(i));
        // A global HTTP proxy outranks a per-network proxy, even for excluded UIDs.
        if(!apps.isEmpty()){
            if(lease(c).contains("owner")&&!release(c))return false;
            if(!empty(raw(c)))return false;
            return ProxyVpnService.start(c,port,apps);
        }
        if(permitted(c)){
            // Prefer silent Settings.Global.HTTP_PROXY (no VPN icon) whenever ADB permission is granted.
            ProxyVpnService.stop(c);
            SharedPreferences store=lease(c);
            String address="127.0.0.1:"+port;
            try{
                String current=raw(c);
                String ours=store.getString("owner",null);
                if(address.equals(current)){
                    if(!address.equals(ours))store.edit().putString("owner",address).commit();
                    if(!globalActive(c,port)){
                        Settings.Global.putString(c.getContentResolver(),Settings.Global.HTTP_PROXY,":0");
                        Settings.Global.putString(c.getContentResolver(),Settings.Global.HTTP_PROXY,address);
                    }
                    return true;
                }
                boolean staleOurs=ours!=null&&ours.equals(current);
                boolean deadLocal=isDeadLocalProxy(current);
                if(!empty(current)&&!staleOurs&&!deadLocal)return false;
                ProxyInfo def=c.getSystemService(ConnectivityManager.class).getDefaultProxy();
                if(def!=null&&!staleOurs&&!deadLocal)return false;
                if(!store.edit().putString("owner",address).commit())return false;
                if(Settings.Global.putString(c.getContentResolver(),Settings.Global.HTTP_PROXY,address))return true;
                store.edit().clear().commit();
            }catch(SecurityException ignored){}
            return false;
        }
        // Zero-ADB path: advertise 127.0.0.1:<port> via Android 10+ proxy-only VpnService (no packet tunneling).
        if(ProxyVpnService.prepared(c)){
            return ProxyVpnService.start(c,port,apps);
        }
        return false;
    }
    static synchronized boolean release(Context c){
        ProxyVpnService.stop(c);
        SharedPreferences store=lease(c);
        String ours=store.getString("owner",null);
        if(ours==null)return true;
        try{
            if(ours.equals(raw(c))){
                if(!permitted(c))return false;
                // Android's proxy observer requires an explicit :0 to clear its in-memory proxy.
                if(!Settings.Global.putString(c.getContentResolver(),Settings.Global.HTTP_PROXY,":0"))return false;
            }
            store.edit().clear().commit();
            return true;
        }catch(SecurityException denied){return false;}
    }
}
