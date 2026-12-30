package kr.kjh.lafhr;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.LocaleManager;
import android.content.Context;
import android.content.res.Configuration;
import android.os.Build;
import android.os.LocaleList;

import java.util.Locale;

/** The empty tag follows the phone. Android 13+ shares this setting with system Settings. */
final class AppLanguage {
    private static final String[] TAGS = {"", "ko", "en", "ja", "zh-Hans", "zh-Hant"};
    private static final String PREFS = "display";
    private static final String LANGUAGE = "language";

    private AppLanguage() {}

    private static String legacyTag(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(LANGUAGE, "");
    }

    static Context localizedContext(Context base) {
        if (Build.VERSION.SDK_INT >= 33) return base;
        String tag = legacyTag(base);
        if (tag.isEmpty()) return base;
        Configuration override = new Configuration();
        override.setLocale(Locale.forLanguageTag(tag));
        return base.createConfigurationContext(override);
    }

    private static int selection(Context context) {
        String tag;
        if (Build.VERSION.SDK_INT >= 33) {
            LocaleList locales = context.getSystemService(LocaleManager.class).getApplicationLocales();
            if (locales.isEmpty()) return 0;
            Locale locale = locales.get(0);
            tag = locale.getLanguage();
            if ("zh".equals(tag)) {
                String script = locale.getScript();
                String region = locale.getCountry();
                boolean traditional = "Hant".equals(script) || (script.isEmpty()
                        && ("TW".equals(region) || "HK".equals(region) || "MO".equals(region)));
                tag = traditional ? "zh-Hant" : "zh-Hans";
            }
        } else {
            tag = legacyTag(context);
        }
        for (int i = 1; i < TAGS.length; i++) {
            if (TAGS[i].equals(tag)) return i;
        }
        return 0;
    }

    static void choose(Activity activity) {
        String[] names = {activity.getString(R.string.system_default), "한국어", "English",
                "日本語", "简体中文", "繁體中文"};
        int current = selection(activity);
        new AlertDialog.Builder(activity)
                .setTitle(R.string.language)
                .setSingleChoiceItems(names, current, (dialog, index) -> {
                    dialog.dismiss();
                    if (index == current) return;
                    String tag = TAGS[index];
                    if (Build.VERSION.SDK_INT >= 33) {
                        activity.getSystemService(LocaleManager.class)
                                .setApplicationLocales(LocaleList.forLanguageTags(tag));
                    } else {
                        activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                                .edit().putString(LANGUAGE, tag).apply();
                        activity.recreate();
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }
}
