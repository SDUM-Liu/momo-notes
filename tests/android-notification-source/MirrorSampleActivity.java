package io.github.sdumliu.momonotes;

import android.app.*;
import android.os.Bundle;

/** A separate test-only app that posts ordinary notifications through Android. */
public class MirrorSampleActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("samples","Samples",NotificationManager.IMPORTANCE_DEFAULT));
        String text = getIntent().getStringExtra("sample");
        nm.notify(1,new Notification.Builder(this,"samples").setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Mirror QA").setContentText(text).setLocalOnly(getIntent().getBooleanExtra("local",false)).build());
        finish();
    }
}
