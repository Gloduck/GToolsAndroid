package cn.mxecy.gtools;

import android.app.LocaleManager;
import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.os.Build;
import android.os.LocaleList;

import java.util.Locale;
import java.util.Objects;

/** Android 13 起与系统的应用语言共用设置，旧系统沿用编辑器的私有偏好。 */
final class AppLanguage {
    private static final String LANGUAGE = "language";
    private static volatile Resources resources;
    private static String language;

    private AppLanguage() {}

    static String selected(Context context) {
        if (Build.VERSION.SDK_INT >= 33) {
            LocaleList locales = context.getSystemService(LocaleManager.class).getApplicationLocales();
            return locales.isEmpty() ? "" : locales.get(0).getLanguage();
        }
        return context.getSharedPreferences("editor-settings", Context.MODE_PRIVATE).getString(LANGUAGE, "");
    }

    static void select(MainActivity activity, String choice) {
        if (Build.VERSION.SDK_INT >= 33) {
            LocaleList locales = choice.isEmpty() ? LocaleList.getEmptyLocaleList()
                    : new LocaleList(Objects.equals(choice, "zh") ? Locale.SIMPLIFIED_CHINESE : Locale.ENGLISH);
            activity.getSystemService(LocaleManager.class).setApplicationLocales(locales);
        } else {
            activity.getSharedPreferences("editor-settings", Context.MODE_PRIVATE)
                    .edit().putString(LANGUAGE, choice).apply();
            activity.updateLanguage();
        }
    }

    static boolean refresh(Context context) {
        String choice = selected(context);
        if (choice.isEmpty()) choice = context.getResources().getConfiguration().getLocales().get(0).getLanguage();
        Locale locale = Objects.equals(choice, "zh") ? Locale.SIMPLIFIED_CHINESE : Locale.ENGLISH;
        if (Objects.equals(language, locale.getLanguage())) return false;

        // 仅切换原生界面使用的资源，保留正在运行的编辑器、浏览器和任务。
        Configuration config = new Configuration();
        config.setLocale(locale);
        resources = context.getApplicationContext().createConfigurationContext(config).getResources();
        language = locale.getLanguage();
        return true;
    }

    static String getString(int id) {
        return resources.getString(id);
    }

    static String getString(int id, Object... args) {
        return resources.getString(id, args);
    }
}
