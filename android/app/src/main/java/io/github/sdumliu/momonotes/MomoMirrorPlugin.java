package io.github.sdumliu.momonotes;

import android.Manifest;
import android.bluetooth.*;
import android.app.NotificationManager;
import android.content.*;
import android.content.pm.*;
import android.os.Build;
import android.os.PowerManager;
import android.net.Uri;
import android.provider.Settings;
import androidx.appcompat.app.AlertDialog;
import com.getcapacitor.*;
import com.getcapacitor.annotation.*;
import java.util.*;

@CapacitorPlugin(name="MomoMirror", permissions={
    @Permission(alias="alerts", strings={Manifest.permission.POST_NOTIFICATIONS}),
    @Permission(alias="bluetooth", strings={Manifest.permission.BLUETOOTH_CONNECT})
})
public final class MomoMirrorPlugin extends Plugin {
    private interface Action { void run() throws Exception; }
    private void ui(PluginCall call, Action a) {
        getActivity().runOnUiThread(() -> {
            try { a.run(); } catch (Exception err) { call.reject(err.getMessage() == null ? "通知互联操作失败" : err.getMessage()); }
        });
    }
    private boolean alerts() {
        MirrorService.channels(getContext());
        NotificationManager manager = getContext().getSystemService(NotificationManager.class);
        return manager.areNotificationsEnabled() && manager.getNotificationChannel(MirrorService.STATUS).getImportance() != NotificationManager.IMPORTANCE_NONE
            && manager.getNotificationChannel(MirrorService.MESSAGES).getImportance() != NotificationManager.IMPORTANCE_NONE;
    }
    @PluginMethod public void state(PluginCall call) {
        ui(call,() -> {
            MirrorService live = MirrorService.live;
            MirrorBinding b = live == null ? null : live.currentBinding();
            boolean running = b != null;
            if (!running) b = MirrorBinding.load(getContext());
            Set<String> selected = savedSources();
            JSObject o = new JSObject().put("access",MirrorListener.access(getContext())).put("alerts",alerts())
                .put("backgroundAllowed",getContext().getSystemService(PowerManager.class).isIgnoringBatteryOptimizations(getContext().getPackageName()))
                .put("defaultAll",selected == null).put("apps",selected == null ? 0 : selected.size())
                .put("role",b == null ? "" : b.role);
            if (b != null) {
                o.put("bluetoothSupported",MirrorBluetooth.adapter(getContext()) != null);
                o.put("bluetoothAllowed",MirrorBluetooth.permitted(getContext()));
                o.put("bluetoothSelected",getContext().getSharedPreferences("mirror-bluetooth",Context.MODE_PRIVATE).contains(b.room));
                o.put("code",b.code()).put("fingerprint",b.receiver() ? "" : MirrorService.fingerprint(b.ownPublic));
                String status = running ? live.status : "已保存配对信息，可恢复后台连接";
                if (b.receiver() && b.remote.isEmpty() && !b.inviting()) status = "配对码已过期，请停止并重新生成";
                if (!b.receiver() && !MirrorListener.access(getContext())) status = "通知使用权已关闭，已暂停共享";
                o.put("running",running).put("status",status).put("pending",!running || !b.inviting() ? "" : live.pending);
            }
            call.resolve(o);
        });
    }
    @PluginMethod public void enableAlerts(PluginCall call) {
        if (Build.VERSION.SDK_INT >= 33 && getPermissionState("alerts") != PermissionState.GRANTED) {
            requestPermissionForAlias("alerts",call,"alertsResult");
        } else {
            ui(call,() -> {
                if (!alerts()) getActivity().startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE,getContext().getPackageName()));
                call.resolve();
            });
        }
    }
    @PermissionCallback private void alertsResult(PluginCall call) {
        if (!alerts()) {
            getActivity().startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE,getContext().getPackageName()));
        }
        call.resolve();
    }
    @PluginMethod public void openAccess(PluginCall call) {
        ui(call,() -> { getActivity().startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)); call.resolve(); });
    }
    @PluginMethod public void bluetoothSettings(PluginCall call) {
        ui(call,() -> { getActivity().startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)); call.resolve(); });
    }
    @PluginMethod public void setupBluetooth(PluginCall call) {
        if (!MirrorBluetooth.permitted(getContext())) requestPermissionForAlias("bluetooth",call,"bluetoothResult");
        else bluetoothResult(call);
    }
    @PermissionCallback private void bluetoothResult(PluginCall call) {
        ui(call,() -> {
            if (!MirrorBluetooth.permitted(getContext())) throw new IllegalStateException("请在桃桃的应用权限中允许「附近的设备」，互联网连接仍可使用。");
            MirrorBinding b = MirrorBinding.load(getContext());
            if (b == null) throw new IllegalStateException("请先建立通知配对");
            BluetoothAdapter adapter = MirrorBluetooth.adapter(getContext());
            if (adapter == null || !adapter.isEnabled()) throw new IllegalStateException("请先打开系统蓝牙");
            if (b.receiver()) {
                if (MirrorService.live != null) MirrorService.live.startBluetooth();
                call.resolve(); return;
            }
            List<BluetoothDevice> devices = new ArrayList<>(adapter.getBondedDevices());
            if (devices.isEmpty()) throw new IllegalStateException("请先在系统蓝牙设置里将两台手机配对，再选择接收手机");
            String[] labels = new String[devices.size()];
            for (int i=0;i<labels.length;i++) {
                BluetoothDevice d = devices.get(i);
                labels[i] = (d.getName() == null ? "蓝牙设备" : d.getName()) + " · " + d.getAddress();
            }
            new AlertDialog.Builder(getActivity()).setTitle("选择已配对的接收手机").setItems(labels,(dialog,i) -> {
                getContext().getSharedPreferences("mirror-bluetooth",Context.MODE_PRIVATE).edit()
                    .putString(b.room,devices.get(i).getAddress()).apply();
                if (MirrorService.live != null) MirrorService.live.bluetoothChanged();
                call.resolve();
            }).setNegativeButton("取消",(dialog,which) -> call.resolve()).setOnCancelListener(dialog -> call.resolve()).show();
        });
    }
    @PluginMethod public void allowBackground(PluginCall call) {
        ui(call,() -> {
            Uri pkg = Uri.parse("package:" + getContext().getPackageName());
            try {
                getActivity().startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,pkg));
            } catch (ActivityNotFoundException missing) {
                getActivity().startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,pkg));
            }
            call.resolve();
        });
    }
    private SharedPreferences sourcePrefs() {
        return getContext().getSharedPreferences("mirror-sources",Context.MODE_PRIVATE);
    }
    private Set<String> savedSources() { return sourcePrefs().getStringSet("packages",null); }
    private List<ResolveInfo> launcherApps() {
        Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> apps = new ArrayList<>(getContext().getPackageManager().queryIntentActivities(home,0));
        apps.removeIf(item -> getContext().getPackageName().equals(item.activityInfo.packageName));
        return apps;
    }
    @PluginMethod public void chooseApps(PluginCall call) {
        ui(call,() -> {
            PackageManager pm = getContext().getPackageManager();
            List<ResolveInfo> apps = launcherApps();
            apps.sort(new ResolveInfo.DisplayNameComparator(pm));
            Set<String> saved = savedSources();
            List<String> names = new ArrayList<>(), packages = new ArrayList<>();
            for (ResolveInfo item : apps) {
                String pkg = item.activityInfo.packageName;
                if (packages.contains(pkg)) continue;
                names.add(item.loadLabel(pm).toString()); packages.add(pkg);
            }
            boolean[] selected = new boolean[names.size()];
            for (int i=0;i<selected.length;i++) selected[i]=saved == null || saved.contains(packages.get(i));
            new AlertDialog.Builder(getActivity()).setTitle("允许共享通知的应用")
                .setMultiChoiceItems(names.toArray(new String[0]),selected,(d,i,on) -> selected[i]=on)
                .setPositiveButton("保存",(d,w) -> {
                    Set<String> chosen = new HashSet<>();
                    for (int i=0;i<selected.length;i++) if (selected[i]) chosen.add(packages.get(i));
                    sourcePrefs().edit().putStringSet("packages",chosen).apply();
                    call.resolve();
                }).setNegativeButton("取消",(d,w) -> call.resolve()).setOnCancelListener(d -> call.resolve()).show();
        });
    }
    @PluginMethod public void start(PluginCall call) {
        ui(call,() -> {
            if (!alerts()) throw new IllegalStateException("请先允许桃桃显示通知，并开启通知互联的两个通知类别");
            MirrorBinding b = MirrorBinding.load(getContext());
            String role = call.getString("role","");
            if (role.equals("resume")) {
                if (b == null) throw new IllegalStateException("请先配对");
            } else {
                if (b != null) throw new IllegalStateException("请先停止当前配对");
                if (!role.equals("send") && !role.equals("receive")) throw new IllegalArgumentException("请选择通知角色");
                b = MirrorBinding.create(role.equals("receive") ? null : call.getString("code",""));
            }
            if (!b.receiver() && !MirrorListener.access(getContext()))
                throw new IllegalStateException("请开启发送端通知使用权，返回后再点共享。");
            if (!b.receiver()) {
                Set<String> selected = savedSources();
                if (selected == null) {
                    // Freeze the visible selection when sharing starts. Later installs require opt-in.
                    selected = new HashSet<>();
                    for (ResolveInfo app : launcherApps()) selected.add(app.activityInfo.packageName);
                    if (selected.isEmpty()) throw new IllegalStateException("系统没有列出可共享通知的应用。");
                    sourcePrefs().edit().putStringSet("packages",selected).apply();
                } else if (selected.isEmpty()) {
                    throw new IllegalStateException("请点「选择共享应用」，至少选中一个应用并保存，再点共享。");
                }
            }
            b.save(getContext()); MirrorService.start(getContext()); call.resolve();
        });
    }
    @PluginMethod public void approve(PluginCall call) {
        ui(call,() -> {
            if (MirrorService.live == null) throw new IllegalStateException("请先连接");
            MirrorService.live.approve(call.getString("fingerprint","")); call.resolve();
        });
    }
    @PluginMethod public void stop(PluginCall call) {
        ui(call,() -> { MirrorService.unpair(getContext()); call.resolve(); });
    }
}

