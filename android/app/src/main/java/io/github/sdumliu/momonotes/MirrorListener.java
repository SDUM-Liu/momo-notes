package io.github.sdumliu.momonotes;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.*;
import android.content.pm.PackageManager;
import android.os.Process;
import android.service.notification.*;

public final class MirrorListener extends NotificationListenerService {
    static boolean access(Context c) {
        return c.getSystemService(NotificationManager.class)
            .isNotificationListenerAccessGranted(new ComponentName(c,MirrorListener.class));
    }
    static boolean allowed(Context c,String pkg) {
        return c.getSharedPreferences("mirror-sources",MODE_PRIVATE).getStringSet("packages",java.util.Collections.emptySet()).contains(pkg);
    }
    @Override public void onListenerDisconnected() {
        super.onListenerDisconnected();
        MirrorService service = MirrorService.live;
        MirrorBinding binding = service == null ? null : service.currentBinding();
        if (binding != null && !binding.receiver() && access(this)) {
            requestRebind(new ComponentName(this,MirrorListener.class));
        }
    }
    private static String limit(CharSequence value, int n) {
        return value == null ? "" : value.subSequence(0,Math.min(value.length(),n)).toString();
    }
    @Override public void onNotificationPosted(StatusBarNotification sbn) {
        MirrorService link = MirrorService.live;
        if (link == null || sbn == null || !Process.myUserHandle().equals(sbn.getUser())) return;
        String pkg = sbn.getPackageName();
        if (pkg.equals(getPackageName()) || !allowed(this,pkg)) return;
        Notification n = sbn.getNotification();
        if (n == null || n.extras == null || n.visibility == Notification.VISIBILITY_SECRET ||
                (n.flags & (Notification.FLAG_LOCAL_ONLY | Notification.FLAG_ONGOING_EVENT | Notification.FLAG_GROUP_SUMMARY)) != 0) return;
        try {
            String title = limit(n.extras.getCharSequence(Notification.EXTRA_TITLE),240);
            String body = limit(n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT),1500);
            if (body.isEmpty()) body = limit(n.extras.getCharSequence(Notification.EXTRA_TEXT),1500);
            if (title.isEmpty() && body.isEmpty()) return;
            String label = pkg;
            try {
                PackageManager pm = getPackageManager();
                label = limit(pm.getApplicationLabel(pm.getApplicationInfo(pkg,0)),100);
            } catch (PackageManager.NameNotFoundException ignored) { }
            link.forward(pkg,sbn.getKey(),label,title,body);
        } catch (RuntimeException ignored) { /* Apps may supply unsupported extras. */ }
    }
}

