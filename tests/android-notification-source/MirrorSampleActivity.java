package io.github.sdumliu.momonotes;

import android.app.*;
import android.content.*;
import android.os.Bundle;

/** A separate test-only app that posts ordinary notifications through Android. */
public class MirrorSampleActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        post(this,getIntent());
        finish();
    }
    public static final class Poster extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) { post(context,intent); }
    }
    private static void post(Context context, Intent intent) {
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("samples","Samples",NotificationManager.IMPORTANCE_DEFAULT));
        String text = intent.getStringExtra("sample");
        nm.notify(1,new Notification.Builder(context,"samples").setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Mirror QA").setContentText(text).setLocalOnly(intent.getBooleanExtra("local",false)).build());
    }
}
