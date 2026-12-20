package dev.codexlan.remote;

import android.app.Application;

public final class CodexApplication extends Application {
    @Override public void onCreate() {
        super.onCreate();
        Diagnostics.install(this);
        TransferActions.clearStale(this);
    }
}
