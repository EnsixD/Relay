package ru.relay.app;
import android.app.*;
import ru.relay.network.R;
import android.content.*;
import android.net.ConnectivityManager;
import android.net.Network;
import java.util.Locale;
import java.util.concurrent.*;

public class ProxyService extends Service {
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private volatile boolean closing;
    private final ConnectivityManager.NetworkCallback networks=new ConnectivityManager.NetworkCallback(){
        private Network previous;
        @Override public void onAvailable(Network network){
            Network old=previous;
            previous=network;
            if(old!=null&&!old.equals(network)&&!closing){
                try{worker.execute(()->Engine.instance.networkChanged(ProxyService.this));}
                catch(RejectedExecutionException ignored){}
            }
        }
    };
    @Override public void onCreate(){
        super.onCreate();
        getSystemService(ConnectivityManager.class).registerDefaultNetworkCallback(networks);
    }
    static void start(Context c){
        c.startForegroundService(new Intent(c,ProxyService.class));
    }
    @Override public android.os.IBinder onBind(Intent intent){return null;}
    @Override public int onStartCommand(Intent intent,int flags,int id){
        boolean ru=getSharedPreferences("appearance",MODE_PRIVATE).getBoolean("ru","ru".equals(Locale.getDefault().getLanguage()));
        NotificationManager manager=getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel("relay","Relay",NotificationManager.IMPORTANCE_LOW));
        PendingIntent stop=PendingIntent.getService(this,1,new Intent(this,ProxyService.class).setAction("stop"),PendingIntent.FLAG_IMMUTABLE);
        PendingIntent open=PendingIntent.getActivity(this,2,getPackageManager().getLaunchIntentForPackage(getPackageName()).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),PendingIntent.FLAG_IMMUTABLE);
        Notification n=new Notification.Builder(this,"relay").setSmallIcon(R.drawable.notification)
            .setContentText(ru?"Локальный прокси работает":"Local proxy running").setOngoing(true)
            .setContentIntent(open).addAction(new Notification.Action.Builder(null,ru?"Отключить":"Disconnect",stop).build()).build();
        startForeground(23,n);
        boolean stopping=intent!=null&&"stop".equals(intent.getAction());
        worker.execute(()->{
            Engine e=Engine.instance;
            try{
                if(closing)return;
                e.load(this);
                if(stopping){e.disconnect(this);return;}
                if(!e.wantsService()){stopSelf(id);return;}
                e.ensure(this,null);
                if(!closing)e.syncSystem(this);
            }catch(Exception failure){
                SystemProxy.release(this);
                stopSelf(id);
            }
        });
        return stopping?START_NOT_STICKY:START_STICKY;
    }
    @Override public void onDestroy(){
        closing=true;
        getSystemService(ConnectivityManager.class).unregisterNetworkCallback(networks);
        worker.shutdownNow();
        SystemProxy.release(this);
        super.onDestroy();
    }
    public static class Boot extends BroadcastReceiver {
        @Override public void onReceive(Context c,Intent intent){
            String action=intent.getAction();
            if(Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)){SystemProxy.release(c);return;}
            if(!Intent.ACTION_BOOT_COMPLETED.equals(action)&&!Intent.ACTION_MY_PACKAGE_REPLACED.equals(action))return;
            if(!c.getSystemService(android.os.UserManager.class).isUserUnlocked())return;
            PendingResult pending=goAsync();
            new Thread(()->{
                try{
                    Engine.instance.load(c);
                    if(Engine.instance.wantsService())start(c);
                    else SystemProxy.release(c);
                }catch(Exception ex){SystemProxy.release(c);}
                finally{pending.finish();}
            },"Relay-boot").start();
        }
    }
}