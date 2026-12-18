package dev.joycon2.bridge.util;

import android.content.Context;
import android.content.res.Configuration;
import android.os.Build;

import androidx.appcompat.app.AppCompatDelegate;
import androidx.core.os.LocaleListCompat;

import java.util.Locale;

/** Resolves localized resources across Activities, Services, and background controllers. */
public final class AppLocaleHelper {
    private AppLocaleHelper() {
    }

    public static Context localized(Context context) {
        if (context == null || Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return context;
        }
        LocaleListCompat locales = AppCompatDelegate.getApplicationLocales();
        if (locales.isEmpty() || locales.get(0) == null) {
            return context;
        }
        Configuration config = new Configuration(context.getResources().getConfiguration());
        config.setLocale(locales.get(0));
        return context.createConfigurationContext(config);
    }

    public static String getString(Context context, int resId, Object... args) {
        Context ctx = localized(context);
        return args == null || args.length == 0 ? ctx.getString(resId) : ctx.getString(resId, args);
    }

    public static String activeLanguageCode(Context context) {
        LocaleListCompat appLocales = AppCompatDelegate.getApplicationLocales();
        Locale active = !appLocales.isEmpty() && appLocales.get(0) != null
                ? appLocales.get(0)
                : context.getResources().getConfiguration().getLocales().get(0);
        if (active == null) {
            return "en";
        }
        return "zh".equalsIgnoreCase(active.getLanguage()) ? "zh" : "en";
    }
}
