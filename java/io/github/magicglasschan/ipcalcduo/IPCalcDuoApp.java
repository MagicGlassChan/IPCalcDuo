package io.github.magicglasschan.ipcalcduo;

import android.app.Application;

/** Activates a fully verified GeoLite generation before any Activity or WebView reader exists. */
public class IPCalcDuoApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        GeoUpdateManager.activatePending(this);
    }
}
