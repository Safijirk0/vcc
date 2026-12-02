package ru.vcc.remote;

import android.content.Context;
import android.content.res.Configuration;

import java.util.Locale;

/** Применяет язык, выбранный в настройках приложения. */
final class LocaleHelper {
    private LocaleHelper() {
    }

    static Context wrap(Context context) {
        String language = new Prefs(context).language();
        if (language == null || language.isEmpty()) {
            return context;
        }
        Locale locale = new Locale(language);
        Locale.setDefault(locale);
        Configuration config = new Configuration(context.getResources().getConfiguration());
        config.setLocale(locale);
        return context.createConfigurationContext(config);
    }
}
