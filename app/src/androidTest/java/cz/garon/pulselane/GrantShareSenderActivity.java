package cz.garon.pulselane;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ClipData;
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

/** Separate test APK UID/process; intentionally uses no target APK or Kotlin classes. */
public final class GrantShareSenderActivity extends Activity {
    public static final String RECEIPT = "cz.garon.pulselane.test.GRANT_RECEIPT";
    public static final String CLEANUP = "cz.garon.pulselane.test.GRANT_CLEANUP";
    private final Handler main = new Handler(Looper.getMainLooper());
    private String owner;
    private boolean sent;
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
        TextView label = new TextView(this); label.setText("Owned private URI grant fixture"); setContentView(label);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(cleanup, new IntentFilter(CLEANUP), Context.RECEIVER_EXPORTED);
        else registerReceiver(cleanup, new IntentFilter(CLEANUP));
        main.postDelayed(expiry, 180_000);
    }
    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused || sent || owner == null) return;
        sent = true;
        String target = getIntent().getStringExtra("targetPackage");
        Uri uri = Uri.parse("content://" + GrantAudioFixtureProvider.AUTHORITY + "/" + owner + "/83");
        Intent receipt = new Intent(RECEIPT).setPackage(target).putExtra("owner", owner)
            .putExtra("senderUid", Process.myUid()).putExtra("senderTask", getTaskId());
        try {
            // Deliberately no NEW_TASK: MainActivity first enters this foreign stack.
            Intent share = new Intent(Intent.ACTION_SEND).setType("audio/wav")
                .setComponent(new ComponentName(target, "cz.garon.pulselane.MainActivity"))
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            share.setClipData(ClipData.newRawUri("Owned WAV", uri));
            startActivity(share);
            receipt.putExtra("launched", true);
        } catch (RuntimeException error) { receipt.putExtra("launched", false).putExtra("error", error.toString()); }
        sendBroadcast(receipt);
    }
    @Override public void onSaveInstanceState(Bundle state) { state.putBoolean("sent", sent); super.onSaveInstanceState(state); }
    @Override public void onDestroy() {
        main.removeCallbacks(expiry);
        try { unregisterReceiver(cleanup); } catch (IllegalArgumentException ignored) { }
        super.onDestroy();
    }
}
