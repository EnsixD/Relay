package ru.relay.app;
import android.app.*;
import android.content.Intent;
import android.os.IBinder;

public class ProxyService extends Service {
    @Override public IBinder onBind(Intent intent){return null;}
    @Override public int onStartCommand(Intent intent,int flags,int id){
        if("stop".equals(intent.getAction())){Engine.instance.disconnect(this);stopSelf();return START_NOT_STICKY;}
        boolean ru=intent.getBooleanExtra("ru",false);
        NotificationManager manager=getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel("relay","Relay",NotificationManager.IMPORTANCE_LOW));
        PendingIntent stop=PendingIntent.getService(this,1,new Intent(this,ProxyService.class).setAction("stop"),PendingIntent.FLAG_IMMUTABLE);
        PendingIntent open=PendingIntent.getActivity(this,2,new Intent(this,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),PendingIntent.FLAG_IMMUTABLE);
        Notification n=new Notification.Builder(this,"relay").setSmallIcon(R.drawable.relay).setContentTitle("Relay")
            .setContentText(ru?"Прокси для Telegram включён":"Telegram proxy is running").setOngoing(true)
            .setContentIntent(open).addAction(new Notification.Action.Builder(null,ru?"Остановить":"Stop",stop).build()).build();
        startForeground(23,n);
        return START_NOT_STICKY;
    }
}
