package app.oguri.hub.steps;

import app.oguri.hub.R;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        // The hardware counter resets on reboot; StepStore treats the
        // next reading as steps since boot, so just restart counting.
        // 1.19.2: also on MY_PACKAGE_REPLACED. An update kills the
        // service and nothing revived it until a reboot or opening
        // Steps: the notification and widget froze, and a reboot in
        // that gap lost every step walked since the update.
        StepService.start(ctx);
    }
}
