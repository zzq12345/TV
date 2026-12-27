package com.fongmi.android.tv.setting;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.Configuration;
import android.os.Build;

import com.github.catvod.utils.Prefers;

import java.util.Arrays;
import java.util.Locale;

/**
 * Personal settings ported from OKTV 5.1.6 ("个性设置").
 *
 * Clean re-implementation for FongMi TV 5.9.3: preference keys and defaults
 * follow the OKTV extraction (see OKTV_5.1.6_个性设置源码/README.md), but
 * none of the obfuscated OKTV code (r7.g / glide.f) is copied. All
 * preferences go through {@link Prefers}, the same helper the upstream
 * Setting / PlayerSetting classes use.
 *
 * Items that already existed upstream (size, incognito) delegate to the
 * upstream classes instead of duplicating their keys.
 */
public class CustomSetting {

    public static final int LANGUAGE_SYSTEM = -1;
    public static final int LANGUAGE_ENGLISH = 0;
    public static final int LANGUAGE_CN = 1;
    public static final int LANGUAGE_TW = 2;

    public static final float PLAY_SPEED_DEFAULT = 1.0f;
    public static final float PRESS_SPEED_DEFAULT = 3.0f;

    public static final int EPISODE_SINGLE = 0;
    public static final int EPISODE_MULTI = 1;

    public static final int HOME_UI_SIMPLE = 0;
    public static final int HOME_UI_TVBOX = 1;

    /**
     * One-time migration markers (27 Dec 2026): home UI defaults to the
     * simple style and episode style to a single line. Each setting has
     * its own marker so switching one by hand never skips migrating the
     * other.
     */
    private static final String EPISODE_SINGLE_MIGRATED = "episode_single_migrated_v1";
    private static final String HOME_UI_SIMPLE_MIGRATED = "home_ui_simple_migrated_v1";

    public static final int SEARCH_UI_HORIZONTAL = 0;
    public static final int SEARCH_UI_VERTICAL = 1;

    /** Home function buttons, stored as a comma separated list; empty means all. */
    public static final String[] HOME_BUTTON_KEYS = {"vod", "live", "search", "keep", "push", "setting"};

    private CustomSetting() {
    }

    // ---- already upstream: delegate ----

    public static int getSize() {
        return PlayerSetting.getSize();
    }

    public static void putSize(int size) {
        PlayerSetting.putSize(size);
    }

    public static boolean isIncognito() {
        return Setting.isIncognito();
    }

    public static void putIncognito(boolean incognito) {
        Setting.putIncognito(incognito);
    }

    /**
     * Read an int setting whose default changed: until the migration
     * marker exists (fresh install, or first read after the update on an
     * existing install) the target value is written together with the
     * marker in one edit and returned, switching existing installs over
     * exactly once. Afterwards the stored value wins, so a later manual
     * change back is never overwritten. The target doubles as the
     * fallback default if the key itself is ever missing.
     */
    private static int getMigratedInt(String key, String migratedKey, int target, int min, int max) {
        if (!Prefers.getPrefers().contains(migratedKey)) {
            Prefers.getPrefers().edit().putInt(key, target).putBoolean(migratedKey, true).apply();
            return target;
        }
        return Math.clamp(Prefers.getInt(key, target), min, max);
    }

    /** Store a manual choice and mark the migration done, so it sticks. */
    private static void putMigratedInt(String key, String migratedKey, int value, int min, int max) {
        Prefers.getPrefers().edit().putInt(key, Math.clamp(value, min, max)).putBoolean(migratedKey, true).apply();
    }

    // ---- episode style: 0 single line (default), 1 multi line ----

    public static int getEpisode() {
        return getMigratedInt("episode", EPISODE_SINGLE_MIGRATED, EPISODE_SINGLE, EPISODE_SINGLE, EPISODE_MULTI);
    }

    public static void putEpisode(int episode) {
        putMigratedInt("episode", EPISODE_SINGLE_MIGRATED, episode, EPISODE_SINGLE, EPISODE_MULTI);
    }

    // ---- playback speed ----

    public static float getPlaySpeed() {
        return SpeedSetting.clamp(Prefers.getFloat("play_speed", PLAY_SPEED_DEFAULT));
    }

    public static void putPlaySpeed(float speed) {
        Prefers.put("play_speed", SpeedSetting.clamp(speed));
    }

    public static float getPressSpeed() {
        return SpeedSetting.clampLongPress(Prefers.getFloat("press_speed", PRESS_SPEED_DEFAULT));
    }

    public static void putPressSpeed(float speed) {
        float value = SpeedSetting.clampLongPress(speed);
        Prefers.put("press_speed", value);
        Prefers.put("speed_long_press", value);
    }

    public static String formatSpeed(float speed) {
        return String.format(Locale.getDefault(), "%.2f", speed);
    }

    // ---- fullscreen / small window / home menu keys ----

    public static int getFullscreenMenuKey() {
        return Math.clamp(Prefers.getInt("fullscreen_menu_key", 0), 0, 1);
    }

    public static void putFullscreenMenuKey(int key) {
        Prefers.put("fullscreen_menu_key", Math.clamp(key, 0, 1));
    }

    public static int getSmallWindowBackKey() {
        return Math.clamp(Prefers.getInt("small_window_back_key", 0), 0, 1);
    }

    public static void putSmallWindowBackKey(int key) {
        Prefers.put("small_window_back_key", Math.clamp(key, 0, 1));
    }

    public static int getHomeMenuKey() {
        return Math.clamp(Prefers.getInt("home_menu_key", 0), 0, 9);
    }

    public static void putHomeMenuKey(int key) {
        Prefers.put("home_menu_key", Math.clamp(key, 0, 9));
    }

    // ---- home / search toggles ----

    public static boolean isHomeSiteLock() {
        return Prefers.getBoolean("home_site_lock", false);
    }

    public static void putHomeSiteLock(boolean lock) {
        Prefers.put("home_site_lock", lock);
    }

    public static boolean isAggregatedSearch() {
        return Prefers.getBoolean("aggregated_search", false);
    }

    public static void putAggregatedSearch(boolean aggregated) {
        Prefers.put("aggregated_search", aggregated);
    }

    // home UI: 0 simple style (default), 1 TVBox style
    public static int getHomeUi() {
        return getMigratedInt("home_ui", HOME_UI_SIMPLE_MIGRATED, HOME_UI_SIMPLE, HOME_UI_SIMPLE, HOME_UI_TVBOX);
    }

    public static void putHomeUi(int ui) {
        putMigratedInt("home_ui", HOME_UI_SIMPLE_MIGRATED, ui, HOME_UI_SIMPLE, HOME_UI_TVBOX);
    }

    public static boolean isHomeHistory() {
        return Prefers.getBoolean("home_history", true);
    }

    public static void putHomeHistory(boolean show) {
        Prefers.put("home_history", show);
    }

    public static int getSearchUi() {
        return Math.clamp(Prefers.getInt("search_ui", SEARCH_UI_VERTICAL), SEARCH_UI_HORIZONTAL, SEARCH_UI_VERTICAL);
    }

    public static void putSearchUi(int ui) {
        Prefers.put("search_ui", Math.clamp(ui, SEARCH_UI_HORIZONTAL, SEARCH_UI_VERTICAL));
    }

    public static boolean isRemoveAdvert() {
        if (!Prefers.getPrefers().contains("remove_advert")) return Setting.isAdblock();
        return Prefers.getBoolean("remove_advert", true);
    }

    public static void putRemoveAdvert(boolean remove) {
        Prefers.put("remove_advert", remove);
        Setting.putAdblock(remove);
    }

    // ---- home buttons: comma separated keys, empty = all visible ----

    public static String getHomeButtons() {
        return Prefers.getString("homeButtons", "");
    }

    public static void putHomeButtons(String buttons) {
        Prefers.put("homeButtons", buttons == null ? "" : buttons);
    }

    public static boolean isHomeButtonEnabled(String key) {
        String value = getHomeButtons();
        if (value == null || value.isEmpty()) return true;
        if ("none".equals(value)) return false;
        return Arrays.asList(value.split(",")).contains(key);
    }

    // ---- display overlay ("屏顯"): multi-choice bitmask, key stays "display" ----
    // OKTV screenshot confirms this is multi-choice, not single-choice:
    // time (checked by default), speed, progress (checked by default),
    // title, mini. The earlier single-choice 0-2 reconstruction was wrong.

    public static final int DISPLAY_TIME = 1;
    public static final int DISPLAY_SPEED = 1 << 1;
    public static final int DISPLAY_PROGRESS = 1 << 2;
    public static final int DISPLAY_TITLE = 1 << 3;
    public static final int DISPLAY_MINI = 1 << 4;
    public static final int DISPLAY_ALL = DISPLAY_TIME | DISPLAY_SPEED | DISPLAY_PROGRESS | DISPLAY_TITLE | DISPLAY_MINI;
    public static final int DISPLAY_DEFAULT = DISPLAY_TIME | DISPLAY_PROGRESS;

    /**
     * Migration: legacy single-choice values 0-2 stored under "display"
     * cannot be mapped onto the bitmask (0 would mean "nothing checked",
     * 1/2 would mean time / speed only), so until the user saves the new
     * multi-choice once (marked by the internal "display_v2" flag) any
     * stored value is treated as never-saved and the OKTV default
     * (time + progress) is returned. The external key name is unchanged.
     */
    public static int getDisplayMask() {
        if (!Prefers.getPrefers().contains("display_v2")) return DISPLAY_DEFAULT;
        return Prefers.getInt("display", DISPLAY_DEFAULT) & DISPLAY_ALL;
    }

    public static void putDisplayMask(int mask) {
        Prefers.put("display", mask & DISPLAY_ALL);
        Prefers.put("display_v2", true);
    }

    public static boolean isDisplayEnabled(int bit) {
        return (getDisplayMask() & bit) != 0;
    }

    // ---- language: 0 English, 1 Simplified Chinese, 2 Traditional Chinese ----

    /** Stored choice: -1 follow system (default), 0 English, 1 Simplified, 2 Traditional. */
    public static int getLanguageSetting() {
        return Math.clamp(Prefers.getInt("language", LANGUAGE_SYSTEM), LANGUAGE_SYSTEM, LANGUAGE_TW);
    }

    /** Effective language: manual choice wins, otherwise follow system locale. */
    public static int getLanguage() {
        int language = getLanguageSetting();
        if (language >= 0) return language;
        Locale locale = systemLocale != null ? systemLocale : Locale.getDefault();
        if (!"zh".equals(locale.getLanguage())) return LANGUAGE_ENGLISH;
        String script = locale.getScript();
        if ("Hans".equals(script)) return LANGUAGE_CN;
        if ("Hant".equals(script)) return LANGUAGE_TW;
        String country = locale.getCountry();
        return ("TW".equals(country) || "HK".equals(country) || "MO".equals(country)) ? LANGUAGE_TW : LANGUAGE_CN;
    }

    public static void putLanguage(int language) {
        Prefers.put("language", Math.clamp(language, LANGUAGE_SYSTEM, LANGUAGE_TW));
    }

    private static volatile Locale systemLocale;

    /** Capture the real system locale before wrapLocale overrides Locale default. */
    public static void captureSystemLocale(Context context) {
        if (systemLocale != null) return;
        systemLocale = context.getResources().getConfiguration().locale;
    }

    public static Locale getLocale() {
        switch (getLanguage()) {
            case LANGUAGE_CN:
                return Locale.SIMPLIFIED_CHINESE;
            case LANGUAGE_TW:
                return Locale.TRADITIONAL_CHINESE;
            default:
                return Locale.ENGLISH;
        }
    }

    private static volatile Context localizedBase;
    private static volatile Context localizedContext;
    private static volatile int localizedLanguage = -1;

    /** Wrap a base context with the language chosen in personal settings. */
    public static Context wrapLocale(Context context) {
        captureSystemLocale(context);
        Locale locale = getLocale();
        Locale.setDefault(locale);
        Configuration config = new Configuration(context.getResources().getConfiguration());
        // Preserve display density/font scale: createConfigurationContext
        // otherwise resets them and breaks AutoSize fullscreen scaling,
        // making the leanback UI render small and not fill the screen.
        android.util.DisplayMetrics metrics = context.getResources().getDisplayMetrics();
        if (metrics.densityDpi > 0) config.densityDpi = metrics.densityDpi;
        config.setLocale(locale);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) config.setLocales(new android.os.LocaleList(locale));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
            return context.createConfigurationContext(config);
        }
        return new ContextWrapper(context);
    }

    /**
     * Locale-wrapped view of a long-lived context (the Application),
     * refreshed when the chosen language changes. Resource lookups
     * through the raw Application context would otherwise keep the
     * system language (e.g. simplified values under English labels).
     */
    public static Context localizedContext(Context context) {
        int language = getLanguage();
        Context cached = localizedContext;
        if (cached != null && localizedBase == context && localizedLanguage == language) return cached;
        Context wrapped = wrapLocale(context);
        localizedBase = context;
        localizedContext = wrapped;
        localizedLanguage = language;
        return wrapped;
    }

    // ---- thunder cache dir ----

    public static String getThunderCacheDir() {
        return Prefers.getString("thunder_cache_dir", "");
    }

    public static void putThunderCacheDir(String dir) {
        Prefers.put("thunder_cache_dir", dir == null ? "" : dir);
    }
}
