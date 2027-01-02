package ru.relay.app;

import android.content.*;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.ProxyInfo;
import android.provider.Settings;

/**
 * Prefer the Android system HTTP proxy when permitted. Only the local
 * profile can apply per-app exclusions.
 */
final class SystemProxy {
    static boolean permitted(Context c){
        return c.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS")==PackageManager.PERMISSION_GRANTED;
    }
    static boolean canApply(Context c, boolean hasExclusions){
        return (!hasExclusions && permitted(c)) ||
                (ProxyVpnService.supported() && ProxyVpnService.prepared(c));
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
    static boolean active(Context c,int port,org.json.JSONArray excluded){
        if(port<=0)return false;
        if((excluded!=null&&excluded.length()>0)||!permitted(c))
            return empty(raw(c))&&ProxyVpnService.matches(port,excluded);
        String address="127.0.0.1:"+port;
        return address.equals(lease(c).getString("owner",null))&&address.equals(raw(c))&&globalActive(c,port);
    }
    static synchronized boolean apply(Context c,int port,org.json.JSONArray excluded){
        if(port<=0||port>65535)return false;
        java.util.ArrayList<String> apps=new java.util.ArrayList<>();
        if(excluded!=null)for(int i=0;i<excluded.length();i++)apps.add(excluded.optString(i));
        // A global HTTP proxy outranks the local profile. Release only our
        // own global setting before switching to per-app exclusions.
        if(!apps.isEmpty()||!permitted(c)){
            if(!ProxyVpnService.prepared(c))return false;
            if(lease(c).contains("owner")&&!release(c))return false;
            if(!empty(raw(c))){
                ProxyVpnService.stop(c);
                return false;
            }
            return ProxyVpnService.start(c,port,apps);
        }
        boolean switching = ProxyVpnService.isActive(port);
        ProxyVpnService.stop(c);
        if(switching) {
            for(int i=0;i<20 && globalActive(c,port);i++) android.os.SystemClock.sleep(20);
        }
        SharedPreferences store=lease(c);
        String address="127.0.0.1:"+port;
        String ours=store.getString("owner",null);
        try{
            String current=raw(c);
            boolean owned=ours!=null&&ours.equals(current);
            // A refused connection or matching address does not prove ownership.
            if(!owned&&(!empty(current)||c.getSystemService(ConnectivityManager.class).getDefaultProxy()!=null))
                return false;
            if(owned&&address.equals(current)&&globalActive(c,port))return true;
            if(!store.edit().putString("owner",address).commit())return false;
            if(Settings.Global.putString(c.getContentResolver(),Settings.Global.HTTP_PROXY,address))return true;
        }catch(SecurityException ignored){
            // Keep the original lease available if the permission was revoked.
        }
        store.edit().putString("owner",ours).commit();
        return false;
    }
    static boolean isDirect(Context c,int releasedPort){
        try{
            // Removing a local proxy profile can reach ConnectivityService
            // slightly later than closing its interface.
            for(int i=0;i<20&&globalActive(c,releasedPort);i++)android.os.SystemClock.sleep(20);
            return empty(raw(c))&&c.getSystemService(ConnectivityManager.class).getDefaultProxy()==null;
        }catch(SecurityException denied){return false;}
    }
    static synchronized boolean release(Context c){
        ProxyVpnService.stop(c);
        SharedPreferences store=lease(c);
        String ours=store.getString("owner",null);
        if(ours==null)return true;
        try{
            String current=raw(c);
            int port=Integer.parseInt(ours.substring(ours.lastIndexOf(':')+1));
            if(ours.equals(current)||(empty(current)&&globalActive(c,port))){
                if(!permitted(c))return false;
                // Android's proxy observer requires an explicit :0 to clear its in-memory proxy.
                if(!Settings.Global.putString(c.getContentResolver(),Settings.Global.HTTP_PROXY,":0"))return false;
                // Keep our lease and listener until ConnectivityService has
                // consumed the change. Another proxy taking over is also fine.
                for(int i=0;i<20&&globalActive(c,port);i++)android.os.SystemClock.sleep(20);
                if(ours.equals(raw(c))||globalActive(c,port))return false;
            }
            return store.edit().clear().commit();
        }catch(SecurityException | NumberFormatException denied){return false;}
    }
}
