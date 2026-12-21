package ru.relay.app;

import android.content.*;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.ProxyInfo;
import android.provider.Settings;

/** Claim only an unused system proxy. Never overwrite another user's or a work profile's proxy. */
final class SystemProxy {
    static boolean permitted(Context c){
        return c.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS")==PackageManager.PERMISSION_GRANTED;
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
    static boolean active(Context c,int port){
        ProxyInfo info=c.getSystemService(ConnectivityManager.class).getDefaultProxy();
        return info!=null&&"127.0.0.1".equals(info.getHost())&&info.getPort()==port;
    }
    static synchronized boolean apply(Context c,int port){
        if(!permitted(c))return false;
        SharedPreferences store=lease(c);
        String address="127.0.0.1:"+port;
        try{
            String current=raw(c);
            if(address.equals(current))return true;
            if(!empty(current)||c.getSystemService(ConnectivityManager.class).getDefaultProxy()!=null)return false;
            if(!store.edit().putString("owner",address).commit())return false;
            if(Settings.Global.putString(c.getContentResolver(),Settings.Global.HTTP_PROXY,address))return true;
            store.edit().clear().commit();
        }catch(SecurityException ignored){}
        return false;
    }
    static synchronized boolean release(Context c){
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