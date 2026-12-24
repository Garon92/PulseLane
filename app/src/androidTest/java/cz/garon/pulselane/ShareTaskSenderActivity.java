package cz.garon.pulselane;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.widget.TextView;

/** Test-APK caller, deliberately independent of target APK classes and Kotlin runtime. */
public final class ShareTaskSenderActivity extends Activity {
    public static final String RECEIPT = "cz.garon.pulselane.test.SHARE_TASK_RECEIPT";
    public static final String CLEANUP = "cz.garon.pulselane.test.SHARE_TASK_CLEANUP";
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean sent;
    private String owner;
    private final Runnable expiry = () -> finishAndRemoveTask();
    private final BroadcastReceiver cleanup = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (owner != null && owner.equals(intent.getStringExtra("owner"))) finishAndRemoveTask();
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        owner = getIntent().getStringExtra("owner");
        if (owner == null || !owner.matches("[a-f0-9]{32}")) { finish(); return; }
        sent = state != null && state.getBoolean("sent");
        TextView label = new TextView(this);
        label.setText("PulseLane external share fixture");
        setContentView(label);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(cleanup, new IntentFilter(CLEANUP), Context.RECEIVER_EXPORTED);
        else registerReceiver(cleanup, new IntentFilter(CLEANUP));
        // Failed instrumentation cannot leave this owned caller indefinitely alive.
        main.postDelayed(expiry, 180_000);
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused || sent || owner == null) return;
        sent = true;
        final Intent request = getIntent();
        final String target = request.getStringExtra("targetPackage");
        final String delivery = request.getStringExtra("delivery");
        final int flags = request.getIntExtra("shareFlags", 0);
        Intent receipt = new Intent(RECEIPT).setPackage(target)
            .putExtra("owner", owner).putExtra("delivery", delivery)
            .putExtra("senderTask", getTaskId()).putExtra("senderPid", Process.myPid())
            .putExtra("senderUid", Process.myUid()).putExtra("shareFlags", flags);
        try {
            Intent share = new Intent(Intent.ACTION_SEND)
                .setComponent(new ComponentName(target, "cz.garon.pulselane.MainActivity"))
                .setDataAndType(Uri.parse("pulselane-share-fixture://" + owner + "/" + delivery), "text/plain")
                .setIdentifier(owner + ":" + delivery)
                .putExtra(Intent.EXTRA_TEXT, request.getStringExtra("shareText"))
                .setFlags(flags);
            startActivity(share);
            receipt.putExtra("launched", true);
        } catch (RuntimeException error) {
            receipt.putExtra("launched", false).putExtra("error", error.toString());
        }
        sendBroadcast(receipt);
        // Keep the foreign task alive. Removing it here would destroy a wrongly hosted MainActivity.
    }

    @Override public void onSaveInstanceState(Bundle state) {
        state.putBoolean("sent", sent);
        super.onSaveInstanceState(state);
    }

    @Override public void onDestroy() {
        main.removeCallbacks(expiry);
        try { unregisterReceiver(cleanup); } catch (IllegalArgumentException ignored) { }
        super.onDestroy();
    }
}
