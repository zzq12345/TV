package com.fongmi.android.tv.ui.activity;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.databinding.ActivitySettingCustomBinding;
import com.fongmi.android.tv.event.RefreshEvent;
import com.fongmi.android.tv.setting.CustomSetting;
import com.fongmi.android.tv.setting.Setting;
import com.fongmi.android.tv.ui.base.BaseActivity;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.ResUtil;
import com.github.catvod.utils.Prefers;

/**
 * Personal settings ("个性设置") ported from OKTV 5.1.6 to FongMi TV 5.9.3.
 *
 * Clean re-implementation: the 20 items, preference keys, defaults and
 * click behaviour follow the OKTV extraction, but the code is written
 * against the 5.9.3 upstream APIs (CustomSetting / Prefers /
 * AlertDialog / SeekBar). No obfuscated OKTV code is copied.
 */
public class SettingCustomActivity extends BaseActivity {

    private ActivitySettingCustomBinding mBinding;

    private final ActivityResultLauncher<Uri> pickDir = registerForActivityResult(
            new ActivityResultContracts.OpenDocumentTree(), uri -> {
                if (uri == null) return;
                try {
                    getContentResolver().takePersistableUriPermission(uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                } catch (Exception ignored) {
                }
                CustomSetting.putThunderCacheDir(uri.toString());
                refreshTexts();
            });

    public static void start(Activity activity) {
        activity.startActivity(new Intent(activity, SettingCustomActivity.class));
    }

    @Override
    protected ViewBinding getBinding() {
        return mBinding = ActivitySettingCustomBinding.inflate(getLayoutInflater());
    }

    @Override
    protected void initView(Bundle savedInstanceState) {
        mBinding.size.requestFocus();
        refreshTexts();
    }

    @Override
    protected void initEvent() {
        mBinding.size.setOnClickListener(this::onSize);
        mBinding.episode.setOnClickListener(this::onEpisode);
        mBinding.playSpeed.setOnClickListener(this::onPlaySpeed);
        mBinding.playSpeed.setOnLongClickListener(v -> resetPlaySpeed());
        mBinding.pressSpeed.setOnClickListener(this::onPressSpeed);
        mBinding.pressSpeed.setOnLongClickListener(v -> resetPressSpeed());
        mBinding.fullscreenMenuKey.setOnClickListener(this::onFullscreenMenuKey);
        mBinding.homeSiteLock.setOnClickListener(this::onHomeSiteLock);
        mBinding.incognito.setOnClickListener(this::onIncognito);
        mBinding.smallWindowBackKey.setOnClickListener(this::onSmallWindowBackKey);
        mBinding.homeMenuKey.setOnClickListener(this::onHomeMenuKey);
        mBinding.aggregatedSearch.setOnClickListener(this::onAggregatedSearch);
        mBinding.homeUI.setOnClickListener(this::onHomeUi);
        mBinding.homeButtons.setOnClickListener(this::onHomeButtons);
        mBinding.homeHistory.setOnClickListener(this::onHomeHistory);
        mBinding.searchUI.setOnClickListener(this::onSearchUi);
        mBinding.removeAd.setOnClickListener(this::onRemoveAdvert);
        mBinding.setLanguage.setOnClickListener(this::onLanguage);
        mBinding.cacheDir.setOnClickListener(this::onCacheDir);
        mBinding.display.setOnClickListener(this::onDisplay);
        mBinding.reset.setOnClickListener(this::onReset);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (mBinding != null) refreshTexts();
    }

    private void refreshTexts() {
        mBinding.sizeText.setText(ResUtil.getStringArray(R.array.select_size)[CustomSetting.getSize()]);
        mBinding.episodeText.setText(ResUtil.getStringArray(R.array.select_episode)[CustomSetting.getEpisode()]);
        mBinding.playSpeedText.setText(CustomSetting.formatSpeed(CustomSetting.getPlaySpeed()));
        mBinding.pressSpeedText.setText(CustomSetting.formatSpeed(CustomSetting.getPressSpeed()));
        mBinding.fullscreenMenuKeyText.setText(ResUtil.getStringArray(R.array.select_fullscreen_menu_key)[CustomSetting.getFullscreenMenuKey()]);
        mBinding.homeSiteLockText.setText(Setting.getSwitch(CustomSetting.isHomeSiteLock()));
        mBinding.incognitoText.setText(Setting.getSwitch(CustomSetting.isIncognito()));
        mBinding.smallWindowBackKeyText.setText(ResUtil.getStringArray(R.array.select_small_window_back_key)[CustomSetting.getSmallWindowBackKey()]);
        mBinding.homeMenuKeyText.setText(ResUtil.getStringArray(R.array.select_home_menu_key)[CustomSetting.getHomeMenuKey()]);
        mBinding.aggregatedSearchText.setText(Setting.getSwitch(CustomSetting.isAggregatedSearch()));
        mBinding.homeUIText.setText(ResUtil.getStringArray(R.array.select_home_ui)[CustomSetting.getHomeUi()]);
        mBinding.homeButtonsText.setText(getHomeButtonsText());
        mBinding.homeHistoryText.setText(Setting.getSwitch(CustomSetting.isHomeHistory()));
        mBinding.searchUIText.setText(ResUtil.getStringArray(R.array.select_search_ui)[CustomSetting.getSearchUi()]);
        mBinding.removeAdText.setText(Setting.getSwitch(CustomSetting.isRemoveAdvert()));
        mBinding.languageText.setText(ResUtil.getStringArray(R.array.select_language)[CustomSetting.getLanguageSetting() + 1]);
        String dir = CustomSetting.getThunderCacheDir();
        mBinding.cacheDirText.setText(TextUtils.isEmpty(dir) ? getString(R.string.none) : dir);
        mBinding.displayText.setText(getDisplayText());
    }

    private String getDisplayText() {
        String[] names = ResUtil.getStringArray(R.array.select_display);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < names.length; i++) {
            if (!CustomSetting.isDisplayEnabled(1 << i)) continue;
            if (sb.length() > 0) sb.append(" · ");
            sb.append(names[i]);
        }
        return sb.length() == 0 ? getString(R.string.none) : sb.toString();
    }

    private String getHomeButtonsText() {
        int enabled = 0;
        for (String key : CustomSetting.HOME_BUTTON_KEYS) if (CustomSetting.isHomeButtonEnabled(key)) enabled++;
        return enabled + "/" + CustomSetting.HOME_BUTTON_KEYS.length;
    }

    private int cycle(int current, int count) {
        return current >= count - 1 ? 0 : current + 1;
    }

    private void showChoice(int titleRes, String[] items, int current, ChoiceListener listener) {
        new AlertDialog.Builder(this)
                .setTitle(titleRes)
                .setSingleChoiceItems(items, current, (dialog, which) -> {
                    listener.onChoose(which);
                    dialog.dismiss();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void showSpeedSlider(int titleRes, float current, float min, float max, float step, SpeedListener listener) {
        int steps = Math.round((max - min) / step);
        float[] value = {Math.min(max, Math.max(min, current))};
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int padding = ResUtil.dp2px(24);
        layout.setPadding(padding, padding, padding, padding);
        TextView label = new TextView(this);
        label.setText(CustomSetting.formatSpeed(value[0]));
        label.setTextSize(20);
        layout.addView(label);
        SeekBar seekBar = new SeekBar(this);
        seekBar.setMax(steps);
        seekBar.setProgress(Math.round((value[0] - min) / step));
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                value[0] = min + progress * step;
                label.setText(CustomSetting.formatSpeed(value[0]));
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });
        layout.addView(seekBar);
        new AlertDialog.Builder(this)
                .setTitle(titleRes)
                .setView(layout)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> listener.onChoose(value[0]))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void onSize(View view) {
        CustomSetting.putSize(cycle(CustomSetting.getSize(), ResUtil.getStringArray(R.array.select_size).length));
        refreshTexts();
        RefreshEvent.size();
    }

    private void onEpisode(View view) {
        CustomSetting.putEpisode(cycle(CustomSetting.getEpisode(), ResUtil.getStringArray(R.array.select_episode).length));
        refreshTexts();
    }

    private void onPlaySpeed(View view) {
        showSpeedSlider(R.string.setting_play_speed, CustomSetting.getPlaySpeed(), 0.1f, 5.0f, 0.1f, speed -> {
            CustomSetting.putPlaySpeed(speed);
            refreshTexts();
        });
    }

    private boolean resetPlaySpeed() {
        CustomSetting.putPlaySpeed(CustomSetting.PLAY_SPEED_DEFAULT);
        refreshTexts();
        return true;
    }

    private void onPressSpeed(View view) {
        showSpeedSlider(R.string.setting_press_speed, CustomSetting.getPressSpeed(), 2.0f, 5.0f, 0.5f, speed -> {
            CustomSetting.putPressSpeed(speed);
            refreshTexts();
        });
    }

    private boolean resetPressSpeed() {
        CustomSetting.putPressSpeed(CustomSetting.PRESS_SPEED_DEFAULT);
        refreshTexts();
        return true;
    }

    private void onFullscreenMenuKey(View view) {
        CustomSetting.putFullscreenMenuKey(cycle(CustomSetting.getFullscreenMenuKey(), ResUtil.getStringArray(R.array.select_fullscreen_menu_key).length));
        refreshTexts();
    }

    private void onHomeSiteLock(View view) {
        CustomSetting.putHomeSiteLock(!CustomSetting.isHomeSiteLock());
        refreshTexts();
    }

    private void onIncognito(View view) {
        CustomSetting.putIncognito(!CustomSetting.isIncognito());
        refreshTexts();
    }

    private void onSmallWindowBackKey(View view) {
        CustomSetting.putSmallWindowBackKey(cycle(CustomSetting.getSmallWindowBackKey(), ResUtil.getStringArray(R.array.select_small_window_back_key).length));
        refreshTexts();
    }

    private void onHomeMenuKey(View view) {
        showChoice(R.string.setting_home_menu_key, ResUtil.getStringArray(R.array.select_home_menu_key), CustomSetting.getHomeMenuKey(), key -> {
            CustomSetting.putHomeMenuKey(key);
            refreshTexts();
        });
    }

    private void onAggregatedSearch(View view) {
        CustomSetting.putAggregatedSearch(!CustomSetting.isAggregatedSearch());
        refreshTexts();
    }

    private void onHomeUi(View view) {
        CustomSetting.putHomeUi(cycle(CustomSetting.getHomeUi(), ResUtil.getStringArray(R.array.select_home_ui).length));
        refreshTexts();
    }

    private void onHomeButtons(View view) {
        int[] labels = {R.string.home_vod, R.string.home_live, R.string.home_search, R.string.home_keep, R.string.home_push, R.string.home_setting};
        String[] names = new String[labels.length];
        boolean[] checked = new boolean[labels.length];
        for (int i = 0; i < labels.length; i++) {
            names[i] = getString(labels[i]);
            checked[i] = CustomSetting.isHomeButtonEnabled(CustomSetting.HOME_BUTTON_KEYS[i]);
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.setting_home_buttons)
                .setMultiChoiceItems(names, checked, (dialog, which, isChecked) -> checked[which] = isChecked)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < checked.length; i++) {
                        if (!checked[i]) continue;
                        if (sb.length() > 0) sb.append(",");
                        sb.append(CustomSetting.HOME_BUTTON_KEYS[i]);
                    }
                    CustomSetting.putHomeButtons(sb.length() == 0 ? "none" : sb.toString());
                    refreshTexts();
                    Notify.show(R.string.setting_home_buttons_restart);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void onHomeHistory(View view) {
        CustomSetting.putHomeHistory(!CustomSetting.isHomeHistory());
        refreshTexts();
        RefreshEvent.history();
    }

    private void onSearchUi(View view) {
        CustomSetting.putSearchUi(cycle(CustomSetting.getSearchUi(), ResUtil.getStringArray(R.array.select_search_ui).length));
        refreshTexts();
    }

    private void onRemoveAdvert(View view) {
        boolean remove = !CustomSetting.isRemoveAdvert();
        CustomSetting.putRemoveAdvert(remove);
        Setting.putAdblock(remove);
        refreshTexts();
    }

    private void onLanguage(View view) {
        showChoice(R.string.setting_language, ResUtil.getStringArray(R.array.select_language), CustomSetting.getLanguageSetting() + 1, language -> {
            CustomSetting.putLanguage(language - 1);
            refreshTexts();
            Notify.show(R.string.setting_language_restart);
            recreate();
        });
    }

    private void onCacheDir(View view) {
        pickDir.launch(null);
    }

    private void onDisplay(View view) {
        // Multi-choice like home buttons: bit i of the mask is item i
        // (time / speed / progress / title / mini).
        String[] names = ResUtil.getStringArray(R.array.select_display);
        boolean[] checked = new boolean[names.length];
        for (int i = 0; i < names.length; i++) checked[i] = CustomSetting.isDisplayEnabled(1 << i);
        new AlertDialog.Builder(this)
                .setTitle(R.string.setting_display)
                .setMultiChoiceItems(names, checked, (dialog, which, isChecked) -> checked[which] = isChecked)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    int mask = 0;
                    for (int i = 0; i < checked.length; i++) if (checked[i]) mask |= 1 << i;
                    CustomSetting.putDisplayMask(mask);
                    refreshTexts();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void onReset(View view) {
        new AlertDialog.Builder(this)
                .setTitle(R.string.setting_reset_app_title)
                .setMessage(R.string.setting_reset_app_message)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> resetApp())
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void resetApp() {
        try {
            ActivityManager manager = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            if (manager != null && manager.clearApplicationUserData()) return;
        } catch (Exception ignored) {
        }
        try {
            Prefers.getPrefers().edit().clear().apply();
        } catch (Exception ignored) {
        }
        finishAffinity();
        System.exit(0);
    }

    private interface ChoiceListener {
        void onChoose(int which);
    }

    private interface SpeedListener {
        void onChoose(float speed);
    }
}
