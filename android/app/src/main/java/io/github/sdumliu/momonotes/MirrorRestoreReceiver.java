package io.github.sdumliu.momonotes;

import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

public final class MirrorRestoreReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction())) return;
        try {
            MirrorBinding binding = MirrorBinding.load(context);
            if (binding == null || !context.getSystemService(NotificationManager.class).areNotificationsEnabled()) return;
            if (binding.receiver() ? binding.remote.isEmpty() : !MirrorListener.access(context)) return;
            MirrorService.start(context);
        } catch (Exception e) {
            Log.w("MomoMirror","Background restore unavailable: " + e.getClass().getSimpleName());
        }
    }
}
